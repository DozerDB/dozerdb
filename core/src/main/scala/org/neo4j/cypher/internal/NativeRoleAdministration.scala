/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.neo4j.cypher.internal

import org.dozerdb.security.NativeRolePolicy
import org.dozerdb.security.PolicyPrivilege
import org.neo4j.cypher.internal.AdministrationCommandRuntime.runtimeStringValue
import org.neo4j.cypher.internal.expressions.Parameter
import org.neo4j.cypher.internal.logical.plans._
import org.neo4j.cypher.internal.notification.AssignPrivilegeCommandHasNoEffectNotification
import org.neo4j.cypher.internal.notification.GrantRoleCommandHasNoEffectNotification
import org.neo4j.cypher.internal.notification.ImpossibleRevokeCommandWarning
import org.neo4j.cypher.internal.notification.InternalNotification
import org.neo4j.cypher.internal.notification.RevokePrivilegeCommandHasNoEffectNotification
import org.neo4j.cypher.internal.notification.RevokeRoleCommandHasNoEffectNotification
import org.neo4j.cypher.internal.procs._
import org.neo4j.cypher.internal.{ast => securityAst}
import org.neo4j.exceptions.InvalidArgumentException
import org.neo4j.gqlstatus.PrivilegeGqlCodeEntity
import org.neo4j.graphdb.QueryStatistics
import org.neo4j.graphdb.Transaction
import org.neo4j.internal.kernel.api.security.PrivilegeAction
import org.neo4j.internal.kernel.api.security.SecurityAuthorizationHandler
import org.neo4j.kernel.impl.util.ValueUtils
import org.neo4j.values.AnyValue
import org.neo4j.values.storable.Values
import org.neo4j.values.virtual.MapValue
import org.neo4j.values.virtual.VirtualValues

import scala.jdk.CollectionConverters._

/** Public role plans adapt to a transaction-bound protected policy store. */
final class NativeRoleAdministration(
  engine: ExecutionEngine,
  authorization: SecurityAuthorizationHandler,
  compile: (LogicalPlan, AdministrationCommandRuntimeContext) => ExecutionPlan
) {

  /**
   * A role or privilege step. The operation makes its change and says whether it changed the system graph; the step
   * then counts as Neo4j's shared counting code counts any administration step (`QueryHandler.countSystemUpdates`):
   * one system update when it changed something, none otherwise.
   */
  private def update(
    source: LogicalPlan,
    context: AdministrationCommandRuntimeContext
  )(operation: (Transaction, MapValue) => (Boolean, Set[InternalNotification])): ExecutionPlan =
    UpdatingSystemCommandExecutionPlan(
      "NativeRolePolicy",
      engine,
      authorization,
      "RETURN $" + NativeRoleAdministration.Changed,
      VirtualValues.EMPTY_MAP,
      NativeRoleAdministration.StepCount,
      Some(compile(source, context)),
      parameterTransformer = ParameterTransformer().validate((tx, params) => {
        NativeRoleAdministration.StepCount.reset()
        val (changed, notifications) = operation(tx, params)
        (params.updatedWith(NativeRoleAdministration.Changed, Values.booleanValue(changed)), notifications)
      })
    )

  /** A step that always changes the system graph when it succeeds. */
  private def mutate(
    source: LogicalPlan,
    context: AdministrationCommandRuntimeContext
  )(operation: (Transaction, MapValue) => Unit): ExecutionPlan =
    update(source, context) { (tx, params) =>
      operation(tx, params); (true, Set.empty)
    }

  /** A step that checks and changes nothing. */
  private def check(
    source: LogicalPlan,
    context: AdministrationCommandRuntimeContext
  )(operation: (Transaction, MapValue) => Unit): ExecutionPlan =
    update(source, context) { (tx, params) =>
      operation(tx, params); (false, Set.empty)
    }

  /**
   * A revoke whose role, user or database does not exist changes nothing. Cypher 5 gives Neo4j's warning, with the
   * planner's text of the step and Neo4j's cause; Cypher 25 makes it Neo4j's error: 42001, caused by 42NA8 naming
   * the step, caused by the missing role, user or database.
   */
  private def impossibleRevoke(
    context: AdministrationCommandRuntimeContext,
    command: String,
    entity: PrivilegeGqlCodeEntity,
    name: String
  ): (Boolean, Set[InternalNotification]) = {
    val cause = entity match {
      case PrivilegeGqlCodeEntity.DATABASE => "Database " + PolicyPrivilege.quote(name) + " does not exist."
      case _                               => entity.getDescription + " does not exist."
    }
    if (context.runtimeContext.cypherVersion == CypherVersion.Cypher5)
      (false, Set(ImpossibleRevokeCommandWarning(command, cause)))
    else throw InvalidArgumentException.failedActionEntityNotFound(
      "execute `" + command + "`",
      entity,
      name,
      null,
      command
    )
  }

  private def exists(
    source: LogicalPlan,
    name: Either[String, Parameter],
    shouldExist: Boolean,
    context: AdministrationCommandRuntimeContext
  ): ExecutionPlan =
    UpdatingSystemCommandExecutionPlan(
      "NativeRoleExists",
      engine,
      authorization,
      "RETURN $__dozerRoleExists",
      VirtualValues.EMPTY_MAP,
      QueryHandler.handleResult((_, value, _) => if (value == Values.TRUE) Continue else IgnoreResults),
      Some(compile(source, context)),
      parameterTransformer = ParameterTransformer((tx, _, params) => {
        NativeRolePolicy.lock(tx)
        VirtualValues.map(
          Array("__dozerRoleExists"),
          Array(Values.booleanValue((NativeRolePolicy.find(
            tx,
            runtimeStringValue(name, params)
          ) != null) == shouldExist))
        )
      })
    )

  private def privilege(
    source: LogicalPlan,
    action: securityAst.AdministrationAction,
    scope: PrivilegeCommandScope,
    qualifier: securityAst.PrivilegeQualifier,
    resource: securityAst.ActionResource,
    role: Either[String, Parameter],
    access: String,
    revoke: Boolean,
    immutable: Boolean,
    command: String,
    context: AdministrationCommandRuntimeContext,
    dbms: Boolean = false
  ): ExecutionPlan = {
    if (immutable) throw NativeRolePolicy.invalid("Unsupported immutable privilege commissioning")
    val kernelAction = ActionMapper.asKernelAction(action)
    NativeRolePolicy.validateAction(kernelAction)
    if (kernelAction == PrivilegeAction.MERGE && access == "DENIED" && !revoke)
      throw NativeRolePolicy.invalid("DENY MERGE is not supported; deny its component actions")
    update(source, context) { (tx, params) =>
      NativeRolePolicy.lock(tx)
      val named = scope match {
        case NamedScope(name) if !dbms => Some(runtimeStringValue(name, params))
        case _                         => None
      }
      val database = if (dbms) "DBMS"
      else scope match {
        case AllScope      => "*"
        case HomeScope     => "HOME"
        case NamedScope(_) => named.get.toLowerCase(java.util.Locale.ROOT)
      }
      val (kind, value) = qualifier match {
        case securityAst.LabelQualifier(name)        => ("NODE", name)
        case _: securityAst.LabelAllQualifier        => ("NODE", "*")
        case securityAst.RelationshipQualifier(name) => ("RELATIONSHIP", name)
        case _: securityAst.RelationshipAllQualifier => ("RELATIONSHIP", "*")
        case securityAst.ProcedureQualifier(name)    => ("PROCEDURE", name)
        case _: securityAst.ProcedureAllQualifier    => ("PROCEDURE", "*")
        case securityAst.FunctionQualifier(name)     => ("FUNCTION", name)
        case _: securityAst.FunctionAllQualifier     => ("FUNCTION", "*")
        case securityAst.SettingQualifier(name)      => ("SETTING", name)
        case _: securityAst.SettingAllQualifier      => ("SETTING", "*")
        case securityAst.UserQualifier(name)         => ("USER", runtimeStringValue(name, params, false))
        case _: securityAst.UserAllQualifier         => ("USER", "*")
        case _: securityAst.LoadAllQualifier         => ("ALL DATA", "*")
        case _: securityAst.AllQualifier | _: securityAst.AllDatabasesQualifier => ("database", "*")
        case _ => throw NativeRolePolicy.invalid("Unsupported advanced privilege qualifier")
      }
      val qualifierWildcard = qualifier match {
        case _: securityAst.LabelQualifier | _: securityAst.RelationshipQualifier | _: securityAst.UserQualifier =>
          false
        case _ => value == "*"
      }
      val (resourceType, resourceValue) = resource match {
        case securityAst.PropertyResource(name) => ("property", name)
        case _: securityAst.AllPropertyResource => ("all_properties", "*")
        case securityAst.LabelResource(name)    => ("label", name)
        case _: securityAst.AllLabelResource    => ("all_labels", "*")
        case _: securityAst.FileResource        => ("file", "*")
        case _: securityAst.NoResource          => ("graph", "*")
        case _: securityAst.DatabaseResource    => ("database", "*")
      }
      val roleName = runtimeStringValue(role, params)
      val missingDatabase = revoke && named.isDefined &&
        tx.findNode(org.neo4j.graphdb.Label.label("Database"), "name", database) == null
      // The causes and the command are the ones Neo4j names: the planner's text of this one step.
      if (revoke && NativeRolePolicy.find(tx, roleName) == null)
        impossibleRevoke(context, command, PrivilegeGqlCodeEntity.ROLE, roleName)
      else if (missingDatabase) impossibleRevoke(context, command, PrivilegeGqlCodeEntity.DATABASE, named.get)
      else {
        val valueRecord = new PolicyPrivilege(
          kernelAction,
          PolicyPrivilege.Effect.valueOf(access),
          database,
          PolicyPrivilege.SegmentKind.fromStored(kind),
          if (qualifierWildcard) PolicyPrivilege.Qualifier.all() else PolicyPrivilege.Qualifier.literal(value),
          PolicyPrivilege.ResourceKind.fromStored(resourceType),
          resourceValue
        )
        if (NativeRolePolicy.privilege(tx, roleName, valueRecord, revoke)) (true, Set.empty)
        else (
          false,
          Set(
            if (revoke) RevokePrivilegeCommandHasNoEffectNotification(command)
            else AssignPrivilegeCommandHasNoEffectNotification(command)
          )
        )
      }
    }
  }

  private def showPrivileges(
    source: Option[PrivilegePlan],
    scope: securityAst.ShowPrivilegeScope,
    columns: List[org.neo4j.cypher.internal.expressions.LogicalVariable],
    yields: Option[securityAst.Yield],
    returns: Option[securityAst.Return],
    context: AdministrationCommandRuntimeContext,
    commands: Boolean = false,
    revoke: Boolean = false
  ): ExecutionPlan = {
    val clause = AdministrationShowCommandUtils.generateReturnClause(columns, yields, returns, Seq("role", "action"))
    SystemCommandExecutionPlan(
      "ShowNativePrivileges",
      engine,
      authorization,
      s"UNWIND $$__dozerPrivileges AS row WITH row.access AS access, row.action AS action, row.resource AS resource, row.graph AS graph, row.segment AS segment, row.role AS role, false AS immutable, row.user AS user, row.command AS command, row.roles AS roles, row.users AS users $clause",
      VirtualValues.EMPTY_MAP,
      source = source.map(compile(_, context)),
      parameterTransformer = ParameterTransformer((tx, sc, params) => {
        def named(kind: String, names: List[String]) =
          NativeRolePolicy.inspect(tx, kind, names.asJava, commands, revoke)
        val rows = scope match {
          case securityAst.ShowRolesPrivileges(roles) => named("roles", roles.map(runtimeStringValue(_, params, false)))
          case securityAst.ShowUserPrivileges(Some(user)) =>
            named("users", List(runtimeStringValue(user, params, false)))
          // Without a name: the roles the caller acts with, which an external identity has without a local user.
          case securityAst.ShowUserPrivileges(None) =>
            NativeRolePolicy.inspectCurrent(tx, sc.subject().executingUser(), sc.roles(), commands, revoke)
          case securityAst.ShowUsersPrivileges(users) => named("users", users.map(runtimeStringValue(_, params, false)))
          case _: securityAst.ShowAllPrivileges       => named("all", List.empty[String])
          case _ => throw NativeRolePolicy.invalid("Unsupported authentication-rule privilege inspection")
        }
        VirtualValues.map(Array("__dozerPrivileges"), Array(ValueUtils.of(rows)))
      }),
      cypherVersion = context.runtimeContext.cypherVersion
    )
  }

  val plans: PartialFunction[LogicalPlan, AdministrationCommandRuntimeContext => ExecutionPlan] = {
    case EnsureRoleNotGrantedToAnyAuthRules(Some(source), _, _) => context => compile(source, context)
    case AssertMutablePrivilegesCanBeAssignedToRole(source, role) => context =>
        check(source, context) { (tx, params) => NativeRolePolicy.require(tx, runtimeStringValue(role, params)) }
    case AssertGraphPrivilegeCanBeMutated(source, _, _, _, _, _, _) => context => compile(source, context)
    case AssertDatabasePrivilegeCanBeMutated(source, _, _, _, _, _) => context => compile(source, context)
    case AssertDbmsPrivilegeCanBeMutated(source, _, _, _, _)        => context => compile(source, context)
    case AssertLoadPrivilegeCanBeMutated(source, _, _, _, _, _)     => context => compile(source, context)
    case AssertSecurityDisabled(_) =>
      _ => throw NativeRolePolicy.invalid("Unsupported immutable privilege commissioning")
    case ShowPrivilegeCommands(source, scope, revoke, columns, yields, returns) =>
      context => showPrivileges(source, scope, columns, yields, returns, context, true, revoke)
    case ShowSupportedPrivileges(columns, yields, returns) => context => {
        val clause = AdministrationShowCommandUtils.generateReturnClause(columns, yields, returns, Seq("action"))
        SystemCommandExecutionPlan(
          "ShowNativeSupportedPrivileges",
          engine,
          authorization,
          s"UNWIND $$__dozerCatalog AS row WITH row.action AS action, row.qualifier AS qualifier, row.target AS target, row.scope AS scope, row.description AS description $clause",
          VirtualValues.map(Array("__dozerCatalog"), Array(ValueUtils.of(NativeRolePolicy.catalog()))),
          cypherVersion = context.runtimeContext.cypherVersion
        )
      }
    case ShowPrivileges(source, scope, columns, yields, returns) =>
      context => showPrivileges(source, scope, columns, yields, returns, context)
    case GrantGraphAction(source, action, resource, scope, qualifier, role, immutable, command) =>
      context =>
        privilege(source, action, scope, qualifier, resource, role, "GRANTED", false, immutable, command, context)
    case DenyGraphAction(source, action, resource, scope, qualifier, role, immutable, command) =>
      context =>
        privilege(source, action, scope, qualifier, resource, role, "DENIED", false, immutable, command, context)
    case RevokeGraphAction(source, action, resource, scope, qualifier, role, access, immutable, command) =>
      context => privilege(source, action, scope, qualifier, resource, role, access, true, immutable, command, context)
    case GrantDatabaseAction(source, action, scope, qualifier, role, immutable, command) => context =>
        privilege(
          source,
          action,
          scope,
          qualifier,
          securityAst.DatabaseResource()(org.neo4j.cypher.internal.util.InputPosition.NONE),
          role,
          "GRANTED",
          false,
          immutable,
          command,
          context
        )
    case DenyDatabaseAction(source, action, scope, qualifier, role, immutable, command) => context =>
        privilege(
          source,
          action,
          scope,
          qualifier,
          securityAst.DatabaseResource()(org.neo4j.cypher.internal.util.InputPosition.NONE),
          role,
          "DENIED",
          false,
          immutable,
          command,
          context
        )
    case RevokeDatabaseAction(source, action, scope, qualifier, role, access, immutable, command) => context =>
        privilege(
          source,
          action,
          scope,
          qualifier,
          securityAst.DatabaseResource()(org.neo4j.cypher.internal.util.InputPosition.NONE),
          role,
          access,
          true,
          immutable,
          command,
          context
        )
    case GrantDbmsAction(source, action, qualifier, role, immutable, command) => context =>
        privilege(
          source,
          action,
          AllScope,
          qualifier,
          securityAst.DatabaseResource()(org.neo4j.cypher.internal.util.InputPosition.NONE),
          role,
          "GRANTED",
          false,
          immutable,
          command,
          context,
          true
        )
    case DenyDbmsAction(source, action, qualifier, role, immutable, command) => context =>
        privilege(
          source,
          action,
          AllScope,
          qualifier,
          securityAst.DatabaseResource()(org.neo4j.cypher.internal.util.InputPosition.NONE),
          role,
          "DENIED",
          false,
          immutable,
          command,
          context,
          true
        )
    case RevokeDbmsAction(source, action, qualifier, role, access, immutable, command) => context =>
        privilege(
          source,
          action,
          AllScope,
          qualifier,
          securityAst.DatabaseResource()(org.neo4j.cypher.internal.util.InputPosition.NONE),
          role,
          access,
          true,
          immutable,
          command,
          context,
          true
        )
    case GrantLoadAction(source, action, resource, qualifier, role, immutable, command) =>
      context =>
        privilege(source, action, AllScope, qualifier, resource, role, "GRANTED", false, immutable, command, context)
    case DenyLoadAction(source, action, resource, qualifier, role, immutable, command) =>
      context =>
        privilege(source, action, AllScope, qualifier, resource, role, "DENIED", false, immutable, command, context)
    case RevokeLoadAction(source, action, resource, qualifier, role, access, immutable, command) =>
      context =>
        privilege(source, action, AllScope, qualifier, resource, role, access, true, immutable, command, context)
    case CreateRole(source, name, immutable) => context => {
        if (immutable) throw NativeRolePolicy.invalid("Unsupported immutable role commissioning")
        mutate(source, context) { (tx, params) =>
          val value = runtimeStringValue(name, params)
          NameValidator.assertValidRoleName(value)
          NativeRolePolicy.create(tx, value)
        }
      }
    case RenameRole(source, from, to) => context =>
        mutate(source, context) { (tx, params) =>
          val name = runtimeStringValue(to, params)
          NameValidator.assertValidRoleName(name)
          NativeRolePolicy.rename(tx, runtimeStringValue(from, params), name)
        }
    case DropRole(source, name) =>
      context =>
        update(source, context) { (tx, params) =>
          (
            NativeRolePolicy.drop(tx, runtimeStringValue(name, params), source.isInstanceOf[AssertRoleCanBeReplaced]),
            Set.empty
          )
        }
    case GrantRoleToUser(source, role, user, command) => context =>
        update(source, context) { (tx, params) =>
          if (NativeRolePolicy.membership(tx, runtimeStringValue(role, params), runtimeStringValue(user, params), true))
            (true, Set.empty)
          else (false, Set(GrantRoleCommandHasNoEffectNotification(command)))
        }
    case RevokeRoleFromUser(source, role, user, command) => context =>
        update(source, context) { (tx, params) =>
          NativeRolePolicy.lock(tx)
          val roleName = runtimeStringValue(role, params)
          val userName = runtimeStringValue(user, params)
          if (NativeRolePolicy.find(tx, roleName) == null)
            impossibleRevoke(context, command, PrivilegeGqlCodeEntity.ROLE, roleName)
          else if (tx.findNode(org.neo4j.graphdb.Label.label("User"), "name", userName) == null)
            impossibleRevoke(context, command, PrivilegeGqlCodeEntity.USER, userName)
          else if (NativeRolePolicy.membership(tx, roleName, userName, false)) (true, Set.empty)
          else (false, Set(RevokeRoleCommandHasNoEffectNotification(command)))
        }
    case CopyRolePrivileges(source, to, from, access) => context =>
        update(source, context) { (tx, params) =>
          (
            NativeRolePolicy.copy(tx, runtimeStringValue(from, params), runtimeStringValue(to, params), access),
            Set.empty
          )
        }
    case RequireRole(source, name) => context =>
        check(source, context) { (tx, params) => NativeRolePolicy.require(tx, runtimeStringValue(name, params)) }
    case AssertRoleCanBeDropped(source, name) => context =>
        check(source, context) { (_, params) => NativeRolePolicy.protectPublic(runtimeStringValue(name, params)) }
    case AssertRoleCanBeReplaced(source, name) => context =>
        check(source, context) { (_, params) => NativeRolePolicy.protectPublic(runtimeStringValue(name, params)) }
    case AssertRoleCanBeRenamed(source, name) => context =>
        check(source, context) { (_, params) => NativeRolePolicy.protectPublic(runtimeStringValue(name, params)) }
    case AssertRolePrivilegesCanAllBeCopied(source, _)           => context => compile(source, context)
    case DoNothingIfExists(source, _, RoleEntity, name, _)       => context => exists(source, name, false, context)
    case DoNothingIfNotExists(source, _, RoleEntity, name, _, _) => context => exists(source, name, true, context)
    case EnsureNodeExists(source, _, RoleEntity, name, _, _, _, _) => context =>
        check(source, context) { (tx, params) => NativeRolePolicy.require(tx, runtimeStringValue(name, params)) }
    case ShowRoles(source, extension, all, asCommands, columns, yields, returns) => context => {
        if (extension == ShowRoles.AuthRules) throw NativeRolePolicy.invalid("Unsupported role authentication rules")
        val clause = AdministrationShowCommandUtils.generateReturnClause(columns, yields, returns, Seq("role"))
        val query = if (asCommands)
          s"UNWIND $$__dozerRoles AS row WITH row.command AS command, row.role AS role, row.member AS member, false AS immutable $clause"
        else s"""MATCH (r:DozerSecurityRole)
          OPTIONAL MATCH (u:User)-[:DOZER_MEMBER]->(r)
          WITH r, collect(u.name) AS assigned
          OPTIONAL MATCH (p:User) WHERE r.name = 'PUBLIC'
          WITH r, assigned, collect(p.name) AS everyone
          WITH r, CASE WHEN r.name = 'PUBLIC' THEN everyone ELSE assigned END AS members
          ${if (all) "" else "WHERE size(members) > 0"}
          ${
            if (extension == ShowRoles.Users)
              "UNWIND CASE WHEN size(members) = 0 THEN [null] ELSE members END AS member"
            else ""
          }
          WITH r.name AS role, false AS immutable ${if (extension == ShowRoles.Users) ", member" else ""}
          $clause"""
        SystemCommandExecutionPlan(
          "ShowNativeRoles",
          engine,
          authorization,
          query,
          VirtualValues.EMPTY_MAP,
          source = Some(compile(source, context)),
          parameterTransformer = if (asCommands) ParameterTransformer((tx, _, _) =>
            VirtualValues.map(
              Array("__dozerRoles"),
              Array(ValueUtils.of(NativeRolePolicy.roleCommands(tx, extension == ShowRoles.Users, all)))
            )
          )
          else ParameterTransformer((tx, _, _) => {
            NativeRolePolicy.requirePolicy(tx)
            VirtualValues.EMPTY_MAP
          }),
          cypherVersion = context.runtimeContext.cypherVersion
        )
      }
  }
}

object NativeRoleAdministration {

  /** The parameter by which a step's query returns whether its change was made. */
  private[internal] val Changed = "__dozerChanged"

  /**
   * Counts a role or privilege step as Neo4j counts any administration step: one system update when it changed the
   * system graph. The step's query returns the flag its transformer set; the query is consumed, and the count taken,
   * on the executing thread (`SystemCommandQuerySubscriber`), so the flag is handed over there and nowhere else.
   * The flag is cleared on every path: when the step's transformer starts (so a flag a failed step left on a pooled
   * thread is never counted), when the step's query fails, and when the count is taken. Recheck the same-thread
   * assumption on every Neo4j upgrade: if the count were taken on another thread, every step would count zero.
   */
  private[internal] object StepCount extends QueryHandler {
    private val changed = new ThreadLocal[java.lang.Boolean]

    def reset(): Unit = changed.remove()

    override def onResult(offset: Int, value: AnyValue, p: MapValue): QueryHandlerResult = {
      changed.set(value == Values.TRUE)
      Continue
    }

    override def onError(t: Throwable, p: MapValue): Throwable = {
      changed.remove()
      t
    }

    override def countSystemUpdates(statistics: QueryStatistics): Int =
      try {
        if (changed.get == java.lang.Boolean.TRUE) 1 else 0
      } finally {
        changed.remove()
      }
  }
}
