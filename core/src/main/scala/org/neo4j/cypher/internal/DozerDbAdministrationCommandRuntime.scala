/*
 * Copyright (c) "Neo4j"
 * Neo4j Sweden AB [http://neo4j.com]
 *
 * This file is part of Neo4j.
 *
 * Neo4j is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

/*
 *  Modifications Copyright (c) DozerDB
 *  https://dozerdb.org
 */

package org.neo4j.cypher.internal

import org.neo4j.common.DependencyResolver
import org.neo4j.configuration.Config
import org.neo4j.configuration.DozerDbSettings
import org.neo4j.configuration.GraphDatabaseSettings
import org.neo4j.configuration.helpers.DatabaseNameValidator
import org.neo4j.cypher.internal.AdministrationCommandRuntime.DatabaseNameFields
import org.neo4j.cypher.internal.AdministrationCommandRuntime.checkNamespaceExists
import org.neo4j.cypher.internal.AdministrationCommandRuntime.getDatabaseNameFields
import org.neo4j.cypher.internal.AdministrationCommandRuntime.getNameFields
import org.neo4j.cypher.internal.AdministrationCommandRuntime.internalKey
import org.neo4j.cypher.internal.AdministrationCommandRuntime.makeRenameExecutionPlan
import org.neo4j.cypher.internal.AdministrationCommandRuntime.runtimeStringValue
import org.neo4j.cypher.internal.administration.CommunityAlterDatabaseExecutionPlanner
import org.neo4j.cypher.internal.administration.DoNothingExecutionPlanner
import org.neo4j.cypher.internal.administration.DozerDbAlterUserExecutionPlanner
import org.neo4j.cypher.internal.administration.DozerDbCreateUserExecutionPlanner
import org.neo4j.cypher.internal.administration.DropUserExecutionPlanner
import org.neo4j.cypher.internal.administration.EnsureNodeExistsExecutionPlanner
import org.neo4j.cypher.internal.administration.SetOwnPasswordExecutionPlanner
import org.neo4j.cypher.internal.administration.SystemProcedureCallPlanner
import org.neo4j.cypher.internal.ast.AdministrationAction
import org.neo4j.cypher.internal.ast.DatabaseName
import org.neo4j.cypher.internal.ast.DbmsAction
import org.neo4j.cypher.internal.ast.DropDatabaseAliasAction
import org.neo4j.cypher.internal.ast.NoOptions
import org.neo4j.cypher.internal.ast.StartDatabaseAction
import org.neo4j.cypher.internal.ast.StopDatabaseAction
import org.neo4j.cypher.internal.expressions.Parameter
import org.neo4j.cypher.internal.logical.plans.AdministrationCommandLogicalPlan
import org.neo4j.cypher.internal.logical.plans.AllowedNonAdministrationCommands
import org.neo4j.cypher.internal.logical.plans.AlterDatabase
import org.neo4j.cypher.internal.logical.plans.AlterUser
import org.neo4j.cypher.internal.logical.plans.AlterUsers
import org.neo4j.cypher.internal.logical.plans.AssertAllowedDatabaseAction
import org.neo4j.cypher.internal.logical.plans.AssertAllowedDbmsActions
import org.neo4j.cypher.internal.logical.plans.AssertAllowedDbmsActionsOrSelf
import org.neo4j.cypher.internal.logical.plans.AssertCanAlterDatabase
import org.neo4j.cypher.internal.logical.plans.AssertCanDropDatabase
import org.neo4j.cypher.internal.logical.plans.AssertManagementActionNotBlocked
import org.neo4j.cypher.internal.logical.plans.AssertNotCurrentUser
import org.neo4j.cypher.internal.logical.plans.AssertNotGraphShard
import org.neo4j.cypher.internal.logical.plans.AssertNotInvalidActionOnShard
import org.neo4j.cypher.internal.logical.plans.AssertNotPropertyShard
import org.neo4j.cypher.internal.logical.plans.AssertNotShardedDatabase
import org.neo4j.cypher.internal.logical.plans.AssertNotVirtualSpd
import org.neo4j.cypher.internal.logical.plans.CheckNativeAuthentication
import org.neo4j.cypher.internal.logical.plans.CreateDatabase
import org.neo4j.cypher.internal.logical.plans.CreateUser
import org.neo4j.cypher.internal.logical.plans.DoNothingIfDatabaseExists
import org.neo4j.cypher.internal.logical.plans.DoNothingIfDatabaseNotExists
import org.neo4j.cypher.internal.logical.plans.DoNothingIfExists
import org.neo4j.cypher.internal.logical.plans.DoNothingIfNotExists
import org.neo4j.cypher.internal.logical.plans.DropDatabase
import org.neo4j.cypher.internal.logical.plans.DropUser
import org.neo4j.cypher.internal.logical.plans.EnsureDatabaseSafeToDelete
import org.neo4j.cypher.internal.logical.plans.EnsureNameIsNotAmbiguous
import org.neo4j.cypher.internal.logical.plans.EnsureNodeExists
import org.neo4j.cypher.internal.logical.plans.EnsureValidNonSystemDatabase
import org.neo4j.cypher.internal.logical.plans.EnsureValidNumberOfDatabases
import org.neo4j.cypher.internal.logical.plans.GrantRoleToUser
import org.neo4j.cypher.internal.logical.plans.LogSystemCommand
import org.neo4j.cypher.internal.logical.plans.LogicalPlan
import org.neo4j.cypher.internal.logical.plans.NameValidator
import org.neo4j.cypher.internal.logical.plans.PrivilegePlan
import org.neo4j.cypher.internal.logical.plans.RenameUser
import org.neo4j.cypher.internal.logical.plans.SetOwnPassword
import org.neo4j.cypher.internal.logical.plans.ShowUsers
import org.neo4j.cypher.internal.logical.plans.StartDatabase
import org.neo4j.cypher.internal.logical.plans.StopDatabase
import org.neo4j.cypher.internal.logical.plans.SystemProcedureCall
import org.neo4j.cypher.internal.procs.ActionMapper
import org.neo4j.cypher.internal.procs.AuthorizationAndPredicateExecutionPlan
import org.neo4j.cypher.internal.procs.Continue
import org.neo4j.cypher.internal.procs.ParameterTransformer
import org.neo4j.cypher.internal.procs.ParameterTransformer.ParameterGenerationFunction
import org.neo4j.cypher.internal.procs.PredicateExecutionPlan
import org.neo4j.cypher.internal.procs.QueryHandler
import org.neo4j.cypher.internal.procs.SystemCommandExecutionPlan
import org.neo4j.cypher.internal.procs.ThrowException
import org.neo4j.cypher.internal.procs.UpdatingSystemCommandExecutionPlan
import org.neo4j.cypher.rendering.QueryRenderer
import org.neo4j.dbms.api.DatabaseExistsHelper
import org.neo4j.dbms.api.DatabaseLimitReachedException
import org.neo4j.dbms.database.DefaultSystemGraphComponent
import org.neo4j.dbms.database.DroppedStoreDumps
import org.neo4j.dbms.database.DroppedStores
import org.neo4j.dbms.systemgraph.SecurityGraphDbmsModel.USER_NAME_PROPERTY
import org.neo4j.dbms.systemgraph.TopologyGraphDbmsModelConstants.DATABASE_NAME
import org.neo4j.dbms.systemgraph.TopologyGraphDbmsModelConstants.DATABASE_NAME_PROPERTY
import org.neo4j.dbms.systemgraph.TopologyGraphDbmsModelConstants.GRAPH_SHARD
import org.neo4j.dbms.systemgraph.TopologyGraphDbmsModelConstants.NAMESPACE_PROPERTY
import org.neo4j.dbms.systemgraph.TopologyGraphDbmsModelConstants.PROPERTY_SHARD
import org.neo4j.dbms.systemgraph.TopologyGraphDbmsModelConstants.SPD
import org.neo4j.dbms.systemgraph.TopologyGraphDbmsModelConstants.TARGETS
import org.neo4j.exceptions.CantCompileQueryException
import org.neo4j.exceptions.CypherExecutionException
import org.neo4j.exceptions.DatabaseAdministrationOnFollowerException
import org.neo4j.exceptions.InvalidArgumentException
import org.neo4j.exceptions.InvalidSemanticsException
import org.neo4j.exceptions.Neo4jException
import org.neo4j.gqlstatus.GqlHelper
import org.neo4j.gqlstatus.PrivilegeGqlCodeEntity
import org.neo4j.graphdb.security.AuthorizationViolationException
import org.neo4j.internal.kernel.api.security.AbstractSecurityLog
import org.neo4j.internal.kernel.api.security.AdminActionOnResource
import org.neo4j.internal.kernel.api.security.AdminActionOnResource.DatabaseScope
import org.neo4j.internal.kernel.api.security.PermissionState
import org.neo4j.internal.kernel.api.security.SecurityAuthorizationHandler
import org.neo4j.internal.kernel.api.security.SecurityContext
import org.neo4j.internal.kernel.api.security.SecurityExceptionLogger
import org.neo4j.internal.kernel.api.security.Segment
import org.neo4j.internal.kernel.api.security.StaticAccessMode
import org.neo4j.kernel.api.exceptions.Status
import org.neo4j.kernel.api.exceptions.Status.HasStatus
import org.neo4j.kernel.database.NamedDatabaseId
import org.neo4j.kernel.database.NormalizedDatabaseName
import org.neo4j.kernel.impl.api.security.RestrictedAccessMode
import org.neo4j.kernel.impl.query.TransactionalContext.DatabaseMode
import org.neo4j.server.security.systemgraph.ShowUsersOutput
import org.neo4j.server.security.systemgraph.UserSecurityGraphComponent
import org.neo4j.values.storable.BooleanValue
import org.neo4j.values.storable.LongValue
import org.neo4j.values.storable.TextValue
import org.neo4j.values.storable.UTF8StringValue
import org.neo4j.values.storable.Value
import org.neo4j.values.storable.Values
import org.neo4j.values.virtual.MapValue
import org.neo4j.values.virtual.VirtualValues

import java.util.concurrent.ThreadLocalRandom

/**
 * This runtime takes on queries that work on the system database, such as multi-database and security administration commands.
 * The planning requirements for these are much simpler than normal Cypher commands, and as such the runtime stack is also different.
 *
 * Derived from Neo4j's community administration runtime. The DozerDB delta is the set of multi-database
 * commands (CREATE, DROP, START and STOP DATABASE and their guard plans) that community rejects, plus
 * the user commands that community restricts.
 */
case class DozerDbAdministrationCommandRuntime(
  normalExecutionEngine: ExecutionEngine,
  resolver: DependencyResolver,
  extraLogicalToExecutable: PartialFunction[LogicalPlan, AdministrationCommandRuntimeContext => ExecutionPlan] =
    DozerDbAdministrationCommandRuntime.emptyLogicalToExecutable
) extends AdministrationCommandRuntime {

  override def name: String = "dozerdb enhanced community administration-commands"

  private val securityLog = resolver.resolveDependency(classOf[AbstractSecurityLog])

  private lazy val securityAuthorizationHandler =
    new SecurityAuthorizationHandler(securityLog)

  private val config: Config = resolver.resolveDependency(classOf[Config])

  private val authEnabled: Boolean =
    config.get(org.neo4j.configuration.GraphDatabaseSettings.auth_enabled).booleanValue()

  private lazy val evidenceLog: org.dozerdb.security.SecurityEvidenceLog =
    resolver.resolveDependency(classOf[org.dozerdb.security.SecurityEvidenceLog])

  /**
   * Whether the command was given IF EXISTS for {@code databaseName}: its plan has, below this step, the step that
   * does nothing when that database is missing. Alias commands, whose IF EXISTS names the alias, never reach the
   * steps that ask this in DozerDB's runtime.
   */
  private def ifDatabaseExists(plan: LogicalPlan, databaseName: DatabaseName): Boolean = plan match {
    case DoNothingIfDatabaseNotExists(_, _, name, _, _, _) if name == databaseName => true
    case other => other.lhs.exists(ifDatabaseExists(_, databaseName))
  }

  /** Whether this is the drop of CREATE OR REPLACE DATABASE: the plan below checks the right to create a database. */
  private def replacing(plan: LogicalPlan): Boolean = plan match {
    case AssertAllowedDbmsActions(_, actions) if actions.contains(org.neo4j.cypher.internal.ast.CreateDatabaseAction) =>
      true
    case other => other.lhs.exists(replacing)
  }

  /**
   * The outcome of a step that finds no database where an earlier step found one, typically because a concurrent
   * DROP removed it since: with IF EXISTS the command does nothing, as for a database that never existed; without
   * it, Neo4j's client error for an administration command on a missing database
   * (Neo.ClientError.Database.DatabaseNotFound, "Failed to <action> the specified database ..."), not a server error.
   */
  private def missingDatabase(
    source: LogicalPlan,
    databaseName: DatabaseName,
    action: String,
    params: MapValue
  ): Option[org.neo4j.cypher.internal.procs.QueryHandlerResult] =
    if (ifDatabaseExists(source, databaseName)) Some(org.neo4j.cypher.internal.procs.IgnoreResults)
    else Some(ThrowException(org.neo4j.dbms.api.DatabaseNotFoundHelper.failedAction(
      action,
      runtimeStringValue(databaseName, params),
      AdministrationCommandRuntime.getParameterName(databaseName.asLegacyName).orNull
    )))

  /**
   * Makes the commands that create, drop, start, stop or alter a database run one at a time: the transaction takes
   * the write lock of the system database's own record before the command first reads the system graph, and holds
   * it until it ends, which is after the system graph listener has carried the command out. Reads of the system
   * graph take no locks, so without this a command decides on what a concurrent command is about to change: a
   * CREATE DATABASE IF NOT EXISTS finds no database and then collides with the one being created, and a
   * DROP DATABASE IF EXISTS finds the database another drop is deleting and orders a second deletion of the
   * name's files. Under the lock the later command reads what the earlier one committed.
   */
  private val oneDatabaseAdministrationAtATime: ParameterGenerationFunction = (tx, _, _) => {
    val system = tx.findNode(
      org.neo4j.graphdb.Label.label("Database"),
      DATABASE_NAME_PROPERTY,
      NamedDatabaseId.SYSTEM_DATABASE_NAME
    )
    // Without its record there is nothing to lock; running the command unserialised would bring the races back.
    if (system == null) throw new IllegalStateException(
      "The record of the system database was not found in the system graph, so database administration " +
        "commands cannot be run one at a time. The command was not run."
    )
    tx.acquireWriteLock(system)
    MapValue.EMPTY
  }

  /**
   * A step that takes the database administration lock after `source` has run, for the plans Neo4j's planners
   * build, which read the system graph without a parameter transformer of ours.
   */
  private def thenLockDatabaseAdministration(source: ExecutionPlan): ExecutionPlan =
    UpdatingSystemCommandExecutionPlan(
      "LockDatabaseAdministration",
      normalExecutionEngine,
      securityAuthorizationHandler,
      " RETURN true AS locked",
      VirtualValues.EMPTY_MAP,
      QueryHandler.handleResult((_, _, _) => Continue),
      Some(source),
      parameterTransformer = ParameterTransformer().generate(oneDatabaseAdministrationAtATime)
    )

  // A failed update of the system graph by CREATE, DROP, START or STOP DATABASE is reported with an exception that
  // carries a status. Neo4j's `QueryHandler.handleError` requires that of the mapping of a failure that has one and,
  // where assertions are enabled, enforces it by throwing from the subscriber's `onError`; the plan that ran the
  // update discards what its execution throws, so the failure was then lost, the command reported success and what
  // the failed update had already written was committed: `Database` and `DatabaseName` records with labels and no
  // properties. Without assertions the failure reached the client with no status of its own.

  /** Whether a uniqueness constraint of the system graph refused the update: the name is taken. */
  private def nameTaken(error: Throwable): Boolean =
    Iterator.iterate(error)(_.getCause).takeWhile(_ != null).take(16).exists(
      _.isInstanceOf[org.neo4j.kernel.api.exceptions.schema.UniquePropertyValueValidationException]
    )

  /**
   * Refuses, before it commits, a drop whose store directory is a link that would reach files not the database's
   * alone, or that asks for a dump the dumps directory cannot take: writes the refusal, naming the user, to the
   * security log, and fails the command. Nothing has changed; the database is kept.
   */
  private def refuseDrop(
    tx: org.neo4j.graphdb.Transaction,
    securityContext: org.neo4j.internal.kernel.api.security.SecurityContext,
    databaseName: String,
    unusable: java.io.IOException,
    dumpData: Boolean
  ): Nothing = {
    val correlation =
      try {
        org.dozerdb.security.SecurityEvidenceLog.Correlation.capture(
          tx.asInstanceOf[org.neo4j.kernel.impl.coreapi.InternalTransaction].kernelTransaction(),
          "system"
        )
      } catch {
        case _: RuntimeException => org.dozerdb.security.SecurityEvidenceLog.Correlation.UNKNOWN
      }
    evidenceLog.action(
      DroppedStores.refusalAction(dumpData),
      databaseName,
      org.dozerdb.security.SecurityEvidenceLog.REFUSED,
      DroppedStoreDumps.refusalReason(unusable),
      securityContext,
      correlation
    )
    throw new org.neo4j.dbms.api.DatabaseManagementException(
      DroppedStoreDumps.refusalMessage(databaseName, unusable),
      unusable
    )
  }

  private val maximumGdbsAllowed: Integer = config.get(DozerDbSettings.max_databases)

  private lazy val userSecurity: UserSecurityGraphComponent =
    resolver.resolveDependency(classOf[UserSecurityGraphComponent])

  def throwCantCompile(unknownPlan: LogicalPlan): Nothing = {
    throw CantCompileQueryException.planNotRecognisedInAdminCommand(unknownPlan.getClass.getSimpleName)
  }

  override def compileToExecutable(
    state: LogicalQuery,
    context: RuntimeContext,
    databaseMode: DatabaseMode
  ): ExecutionPlan = {
    // Either the logical plan is a command that the partial function logicalToExecutable provides/understands OR we throw an error
    DozerDbAdministrationParameters.compile(state.logicalPlan) { plan =>
      logicalToExecutable.applyOrElse(plan, throwCantCompile).apply(
        AdministrationCommandRuntimeContext(context)
      )
    }
  }

  // When the community commands are run within enterprise, this allows the enterprise commands to be chained
  private def fullLogicalToExecutable = extraLogicalToExecutable orElse logicalToExecutable

  val checkShowUserPrivilegesText: String =
    "Try executing SHOW USER PRIVILEGES to determine the missing or denied privileges. " +
      "In case of missing privileges, they need to be granted (See GRANT). In case of denied privileges, they need to be revoked (See REVOKE) and granted."

  def prettifyActionName(actions: AdministrationAction*): String = {
    actions.map {
      case StartDatabaseAction => "START DATABASE"
      case StopDatabaseAction  => "STOP DATABASE"
      case a                   => a.name
    }.distinct.sorted.mkString(" and/or ")
  }

  private[internal] def adminActionErrorMessage(
    permissionState: PermissionState,
    actions: Seq[AdministrationAction]
  ): String = {
    permissionState match {
      case PermissionState.EXPLICIT_DENY =>
        s"Permission denied for ${prettifyActionName(actions: _*)}. $checkShowUserPrivilegesText"
      case PermissionState.NOT_GRANTED =>
        s"Permission has not been granted for ${prettifyActionName(actions: _*)}. $checkShowUserPrivilegesText"
      case PermissionState.EXPLICIT_GRANT => ""
    }
  }

  private def getSource(
    maybeSource: Option[PrivilegePlan],
    context: AdministrationCommandRuntimeContext
  ): Option[ExecutionPlan] =
    maybeSource match {
      case Some(source) => Some(fullLogicalToExecutable.applyOrElse(source, throwCantCompile).apply(context))
      case _            => None
    }

  private[internal] def checkActions(
    actions: Seq[DbmsAction],
    securityContext: SecurityContext
  ): Seq[(DbmsAction, PermissionState)] =
    actions.map { action =>
      (
        action,
        securityContext.allowsAdminAction(new AdminActionOnResource(
          ActionMapper.asKernelAction(action),
          DatabaseScope.ALL,
          Segment.ALL
        ))
      )
    }

  private def checkAdminRightsForDBMSOrSelf(
    user: Either[String, Parameter],
    actions: Seq[DbmsAction]
  ): AdministrationCommandRuntimeContext => ExecutionPlan = _ => {
    AuthorizationAndPredicateExecutionPlan(
      securityLog,
      (params, securityContext) => {
        if (securityContext.subject().hasUsername(runtimeStringValue(user, params)))
          Seq((null, PermissionState.EXPLICIT_GRANT))
        else checkActions(actions, securityContext)
      },
      violationMessage = adminActionErrorMessage
    )
  }

  private def managementBlocked(command: String, actions: Seq[AdministrationAction]): Boolean = {
    import org.neo4j.configuration.GraphDatabaseInternalSettings
    import org.neo4j.internal.kernel.api.security.PrivilegeAction
    command match {
      case "CREATE DATABASE" | "DROP DATABASE" =>
        config.get(GraphDatabaseInternalSettings.block_create_drop_database).booleanValue()
      case "START DATABASE" | "STOP DATABASE" =>
        config.get(GraphDatabaseInternalSettings.block_start_stop_database).booleanValue()
      case "ALTER DATABASE" =>
        config.get(GraphDatabaseInternalSettings.block_alter_database).booleanValue() &&
        actions.exists(action => ActionMapper.asKernelAction(action) != PrivilegeAction.SET_DEFAULT_LANGUAGE)
      case "ALTER CURRENT USER SET PASSWORD" =>
        config.get(GraphDatabaseInternalSettings.block_alter_current_user).booleanValue()
      case _ => false
    }
  }

  private lazy val nativeRoles = new NativeRoleAdministration(
    normalExecutionEngine,
    securityAuthorizationHandler,
    (plan, context) => fullLogicalToExecutable.applyOrElse(plan, throwCantCompile).apply(context)
  )

  def logicalToExecutable: PartialFunction[LogicalPlan, AdministrationCommandRuntimeContext => ExecutionPlan] =
    nativeRoles.plans orElse baseLogicalToExecutable

  private def baseLogicalToExecutable
    : PartialFunction[LogicalPlan, AdministrationCommandRuntimeContext => ExecutionPlan] = {
    // Check Admin Rights for DBMS commands
    case AssertAllowedDbmsActions(maybeSource, actions) => context =>
        AuthorizationAndPredicateExecutionPlan(
          securityLog,
          (_, securityContext) => checkActions(actions, securityContext),
          violationMessage = adminActionErrorMessage,
          source = getSource(maybeSource, context)
        )

    // Check Admin Rights for DBMS commands or self
    case AssertAllowedDbmsActionsOrSelf(user, actions) =>
      context => checkAdminRightsForDBMSOrSelf(user, actions)(context)

    // Check rights for ALTER DATABASE, does the same as AssertAllowedDbmsActions
    // using the non-composite privileges, since DozerDB doesn't have composite databases
    case AssertCanAlterDatabase(source, database, _, actions) => context =>
        AuthorizationAndPredicateExecutionPlan(
          securityLog,
          (params, securityContext) =>
            actions.map(action =>
              (
                action,
                securityContext.allowsAdminAction(
                  new AdminActionOnResource(
                    ActionMapper.asKernelAction(action),
                    new DatabaseScope(new NormalizedDatabaseName(runtimeStringValue(database, params)).name()),
                    Segment.ALL
                  )
                )
              )
            ),
          violationMessage = adminActionErrorMessage,
          source = getSource(Some(source), context)
        )

    // Check that the specified user is not the logged in user (eg. for some CREATE/DROP/ALTER USER commands)
    case AssertNotCurrentUser(source, userName, verb, violationMessage, errorGqlStatusObject) => context =>
        PredicateExecutionPlan(
          (params, sc) => !sc.subject().hasUsername(runtimeStringValue(userName, params)),
          onViolation = (_, _, sc) =>
            new InvalidArgumentException(
              errorGqlStatusObject,
              s"Failed to $verb the specified user '${sc.subject().executingUser()}': $violationMessage."
            ),
          source = Some(fullLogicalToExecutable.applyOrElse(source, throwCantCompile).apply(context))
        )

    // Check Admin Rights for some Database commands
    case AssertAllowedDatabaseAction(action, database, maybeSource) => context =>
        AuthorizationAndPredicateExecutionPlan(
          securityLog,
          (params, securityContext) =>
            Seq((
              action,
              securityContext.allowsAdminAction(
                new AdminActionOnResource(
                  ActionMapper.asKernelAction(action),
                  new DatabaseScope(new NormalizedDatabaseName(runtimeStringValue(database, params)).name()),
                  Segment.ALL
                )
              )
            )),
          violationMessage = adminActionErrorMessage,
          source = getSource(maybeSource, context)
        )

    // SHOW USERS
    case ShowUsers(source, withAuth, asCommands, symbols, yields, returns) => context => {
        val rowsKey = internalKey(ShowUsersOutput.USERS)

        val genFunc: ParameterGenerationFunction = (tx, securityContext, params) => {
          val outputParams = userSecurity.showUsers(
            tx,
            withAuth,
            DozerDbUserInspectionRuntime.canSeeTags(securityContext),
            asCommands,
            true
          )
          outputParams.toMapValue
        }

        val returnClause =
          AdministrationShowCommandUtils.generateReturnClause(
            symbols,
            yields,
            returns,
            Seq("user")
          )
        SystemCommandExecutionPlan(
          "ShowUsers",
          normalExecutionEngine,
          securityAuthorizationHandler,
          s"""
             |UNWIND $$$rowsKey AS row
             |  OPTIONAL MATCH (u:User {name: row.user})-[:DOZER_MEMBER]->(r:DozerSecurityRole)
             |  WITH row, collect(r.name) + ['PUBLIC'] AS assignedRoles
             |  WITH
             |  row.${ShowUsersOutput.COMMAND} AS command,
             |  row.${ShowUsersOutput.USER} AS user,
             |  assignedRoles AS roles,
             |  row.${ShowUsersOutput.PASSWORD_CHANGE_REQ} AS passwordChangeRequired,
             |  row.${ShowUsersOutput.SUSPENDED} AS suspended,
             |  row.${ShowUsersOutput.HOME} AS home,
             |  row.${ShowUsersOutput.PROVIDER} AS provider,
             |  row.${ShowUsersOutput.AUTH} AS auth,
             |  row.${ShowUsersOutput.TAGS} AS tags
             |$returnClause
             |""".stripMargin,
          VirtualValues.EMPTY_MAP,
          source = Some(fullLogicalToExecutable.applyOrElse(source, throwCantCompile).apply(context)),
          parameterTransformer = ParameterTransformer(genFunc),
          cypherVersion = context.runtimeContext.cypherVersion
        )
      }

    // Unimplemented controls (user tags) must never be accepted as inert metadata. User auth provider links
    // are implemented: they link an external identity to the user when local users are required.
    case user: CreateUser
      if config.get(GraphDatabaseSettings.auth_enabled).booleanValue() &&
        ((user.externalAuths.isEmpty && user.nativeAuth.isEmpty) || user.tags.nonEmpty) =>
      _ =>
        throw new InvalidArgumentException(
          GqlHelper.get50N00("NativePolicy", "Unsupported security mutation"),
          "Unsupported native security mutation: CREATE USER tags"
        )

    case user: AlterUser if user.tags.nonEmpty =>
      _ =>
        throw new InvalidArgumentException(
          GqlHelper.get50N00("NativePolicy", "Unsupported security mutation"),
          "Unsupported native security mutation: ALTER USER tags"
        )

    // CREATE [OR REPLACE] USER foo [IF NOT EXISTS] SET [PLAINTEXT | ENCRYPTED] PASSWORD 'password'
    // CREATE [OR REPLACE] USER foo [IF NOT EXISTS] SET [PLAINTEXT | ENCRYPTED] PASSWORD $password
    case createUser: CreateUser => context =>
        val sourcePlan: Option[ExecutionPlan] =
          Some(fullLogicalToExecutable.applyOrElse(createUser.source, throwCantCompile).apply(context))
        DozerDbCreateUserExecutionPlanner(
          normalExecutionEngine,
          securityAuthorizationHandler,
          config
        ).planCreateUser(
          createUser,
          sourcePlan
        )

    // RENAME USER
    case RenameUser(source, fromUserName, toUserName) => context =>
        val sourcePlan: Option[ExecutionPlan] =
          Some(fullLogicalToExecutable.applyOrElse(source, throwCantCompile).apply(context))
        makeRenameExecutionPlan(
          PrivilegeGqlCodeEntity.USER,
          USER_NAME_PROPERTY,
          fromUserName,
          toUserName,
          params => {
            val toName = runtimeStringValue(toUserName, params)
            NameValidator.assertValidUsername(toName)
          }
        )(sourcePlan, normalExecutionEngine, securityAuthorizationHandler)

    // ALTER USERS is a tag-only command; DozerDB does not support user tags
    case _: AlterUsers => _ =>
        throw CantCompileQueryException.commandUnsupportedInCommunityEdition("ALTER USERS")

    // ALTER USER foo [SET [PLAINTEXT | ENCRYPTED] PASSWORD pw] [CHANGE [NOT] REQUIRED]
    case alterUser: AlterUser => context =>
        val sourcePlan: Option[ExecutionPlan] =
          Some(fullLogicalToExecutable.applyOrElse(alterUser.source, throwCantCompile).apply(context))
        DozerDbAlterUserExecutionPlanner(
          normalExecutionEngine,
          securityAuthorizationHandler,
          userSecurity,
          config
        ).planAlterUser(
          alterUser,
          sourcePlan
        )

    // DROP USER foo [IF EXISTS]
    case DropUser(source, userName) => context =>
        val sourcePlan: Option[ExecutionPlan] =
          Some(fullLogicalToExecutable.applyOrElse(source, throwCantCompile).apply(context))
        DropUserExecutionPlanner(normalExecutionEngine, securityAuthorizationHandler).planDropUser(userName, sourcePlan)

    // ALTER CURRENT USER SET PASSWORD FROM 'currentPassword' TO 'newPassword'
    // ALTER CURRENT USER SET PASSWORD FROM 'currentPassword' TO $newPassword
    // ALTER CURRENT USER SET PASSWORD FROM $currentPassword TO 'newPassword'
    // ALTER CURRENT USER SET PASSWORD FROM $currentPassword TO $newPassword
    case SetOwnPassword(source, newPassword, currentPassword) => context =>
        val sourcePlan: Option[ExecutionPlan] =
          Some(fullLogicalToExecutable.applyOrElse(source, throwCantCompile).apply(context))
        val password = SetOwnPasswordExecutionPlanner(
          normalExecutionEngine,
          securityAuthorizationHandler,
          config,
          securityLog
        ).planSetOwnPassword(
          newPassword,
          currentPassword,
          sourcePlan
        )
        // DozerDB delta: Neo4j reports a refusal of this command to the security log without a context; it is
        // recorded as the changing user's denial, with its reason.
        new DelegatingExecutionPlan(password) {
          override def run(
            queryContext: org.neo4j.cypher.internal.runtime.QueryContext,
            executionMode: org.neo4j.cypher.internal.runtime.ExecutionMode,
            params: MapValue,
            prePopulateResults: Boolean,
            input: org.neo4j.cypher.internal.runtime.InputDataStream,
            subscriber: org.neo4j.kernel.impl.query.QuerySubscriber
          ): org.neo4j.cypher.result.RuntimeResult = securityLog match {
            case provider: org.dozerdb.security.ProviderSecurityLog =>
              provider.ownPasswordChange(
                queryContext.transactionalContext.securityContext,
                () => password.run(queryContext, executionMode, params, prePopulateResults, input, subscriber)
              )
            case _ => password.run(queryContext, executionMode, params, prePopulateResults, input, subscriber)
          }
        }

    case alter: AlterDatabase if alter.options != NoOptions || alter.optionsToRemove.nonEmpty =>
      _ =>
        throw org.dozerdb.security.NativeRolePolicy.invalid(
          "Unsupported database options: CDC transaction-log enrichment is not implemented"
        )

    // The read-only listener consumes this property after the authorized system commit.
    case AlterDatabase(source, databaseName, Some(access), None, NoOptions, language, removeOptions, None)
      if removeOptions.isEmpty =>
      context => {
        val fields = getDatabaseNameFields("databaseName", databaseName)
        val changesKey = internalKey("databaseChanges")
        val changes = scala.collection.mutable.Map[String, org.neo4j.values.AnyValue](
          "access" -> Values.stringValue(
            if (access == org.neo4j.cypher.internal.ast.ReadOnlyAccess) "READ_ONLY" else "READ_WRITE"
          )
        )
        language.foreach(version => changes += "defaultLanguage" -> Values.stringValue(version.persistedValue))
        UpdatingSystemCommandExecutionPlan(
          "AlterDatabaseAccess",
          normalExecutionEngine,
          securityAuthorizationHandler,
          s"""MATCH (n:DatabaseName ${fields.asNodeFilter(
              context.runtimeContext.cypherVersion
            )})-[:TARGETS]->(d:Database)
             |SET d += $$`$changesKey`, d.updated_at = datetime()
             |RETURN d.name
             |""".stripMargin,
          VirtualValues.map(
            fields.keys ++ Array(changesKey),
            fields.values ++ Array(VirtualValues.map(changes.keys.toArray, changes.values.toArray))
          ),
          QueryHandler.handleNoResult(params => missingDatabase(source, databaseName, "alter", params)),
          source = Some(fullLogicalToExecutable.applyOrElse(source, throwCantCompile).apply(context)),
          parameterTransformer =
            ParameterTransformer().generate(oneDatabaseAdministrationAtATime).convert(fields.nameConverter)
        )
      }

    // ALTER DATABASE SET DEFAULT LANGUAGE
    case AlterDatabase(source, databaseName, None, None, NoOptions, Some(defaultLanguageVersion), optionsToRemove, None)
      if optionsToRemove.isEmpty =>
      context => {
        val sourcePlan: Option[ExecutionPlan] =
          Some(fullLogicalToExecutable.applyOrElse(source, throwCantCompile).apply(context))
        CommunityAlterDatabaseExecutionPlanner(
          normalExecutionEngine,
          securityAuthorizationHandler
        ).planAlterDatabase(databaseName, defaultLanguageVersion, sourcePlan, context)
      }

    case AssertNotVirtualSpd(source, databaseName, action, actionVerb) => context =>
        val sourcePlan: Option[ExecutionPlan] =
          Some(fullLogicalToExecutable.applyOrElse(source, throwCantCompile).apply(context))
        val nameFields = getDatabaseNameFields("databaseName", databaseName)

        val parameterTransformer = ParameterTransformer()
          .convert(nameFields.nameConverter)
          .validate(checkNamespaceExists(nameFields, context))

        UpdatingSystemCommandExecutionPlan(
          "AssertNotSpd",
          normalExecutionEngine,
          securityAuthorizationHandler,
          query =
            s"""
               |MATCH (n:$DATABASE_NAME)-[:$TARGETS]->(d:$SPD)
               |  WHERE n.$DATABASE_NAME_PROPERTY = $$`${nameFields.nameKey}`
               |  AND n.$NAMESPACE_PROPERTY = $$`${nameFields.namespaceKey}`
               |RETURN d.$DATABASE_NAME_PROPERTY AS dbName""".stripMargin,
          VirtualValues.map(
            Array(nameFields.nameKey, nameFields.namespaceKey),
            Array(nameFields.nameValue, nameFields.namespaceValue)
          ),
          queryHandler = QueryHandler.handleResult((_, _, _) =>
            ThrowException(
              InvalidSemanticsException.invalidAlterShardedTarget(
                action
              )
            )
          ).handleError((error, params) =>
            (error, error.getCause) match {
              case (e: HasStatus, _) if e.status() == Status.Cluster.NotALeader =>
                DatabaseAdministrationOnFollowerException.notALeader(
                  action,
                  s"Failed to $actionVerb the specified database '${runtimeStringValue(databaseName, params)}'",
                  error
                )
              case _ => error
            }
          ),
          source = sourcePlan,
          parameterTransformer = parameterTransformer
        )

    case AssertNotGraphShard(source, databaseName, action, actionVerb) => context =>
        val sourcePlan: Option[ExecutionPlan] =
          Some(fullLogicalToExecutable.applyOrElse(source, throwCantCompile).apply(context))
        val nameFields = getDatabaseNameFields("databaseName", databaseName)

        val parameterTransformer = ParameterTransformer()
          .convert(nameFields.nameConverter)
          .validate(checkNamespaceExists(nameFields, context))

        UpdatingSystemCommandExecutionPlan(
          "AssertNotGraphShard",
          normalExecutionEngine,
          securityAuthorizationHandler,
          query =
            s"""
               |MATCH (n:$DATABASE_NAME)-[:$TARGETS]->(d:$GRAPH_SHARD)
               |  WHERE n.$DATABASE_NAME_PROPERTY = $$`${nameFields.nameKey}`
               |  AND n.$NAMESPACE_PROPERTY = $$`${nameFields.namespaceKey}`
               |RETURN d.$DATABASE_NAME_PROPERTY AS dbName""".stripMargin,
          VirtualValues.map(
            Array(nameFields.nameKey, nameFields.namespaceKey),
            Array(nameFields.nameValue, nameFields.namespaceValue)
          ),
          queryHandler = QueryHandler.handleResult((_, _, _) =>
            ThrowException(
              InvalidSemanticsException.invalidAlterGraphShardTarget(
                action
              )
            )
          ).handleError((error, params) =>
            (error, error.getCause) match {
              case (e: HasStatus, _) if e.status() == Status.Cluster.NotALeader =>
                DatabaseAdministrationOnFollowerException.notALeader(
                  action,
                  s"Failed to $actionVerb the specified database '${runtimeStringValue(databaseName, params)}'",
                  error
                )
              case _ => error
            }
          ),
          source = sourcePlan,
          parameterTransformer = parameterTransformer
        )

    case AssertNotPropertyShard(source, databaseName, action, actionVerb) => context =>
        val sourcePlan: Option[ExecutionPlan] =
          Some(fullLogicalToExecutable.applyOrElse(source, throwCantCompile).apply(context))
        val nameFields = getDatabaseNameFields("databaseName", databaseName)

        val parameterTransformer = ParameterTransformer()
          .convert(nameFields.nameConverter)
          .validate(checkNamespaceExists(nameFields, context))

        UpdatingSystemCommandExecutionPlan(
          "AssertNotPropertyShard",
          normalExecutionEngine,
          securityAuthorizationHandler,
          query =
            s"""
               |MATCH (n:$DATABASE_NAME)-[:$TARGETS]->(d:$PROPERTY_SHARD)
               |  WHERE n.$DATABASE_NAME_PROPERTY = $$`${nameFields.nameKey}`
               |  AND n.$NAMESPACE_PROPERTY = $$`${nameFields.namespaceKey}`
               |RETURN d.$DATABASE_NAME_PROPERTY AS dbName""".stripMargin,
          VirtualValues.map(
            Array(nameFields.nameKey, nameFields.namespaceKey),
            Array(nameFields.nameValue, nameFields.namespaceValue)
          ),
          queryHandler = QueryHandler.handleResult((_, _, _) =>
            ThrowException(
              InvalidSemanticsException.invalidAlterShardTarget(
                action
              )
            )
          ).handleError((error, params) =>
            (error, error.getCause) match {
              case (e: HasStatus, _) if e.status() == Status.Cluster.NotALeader =>
                DatabaseAdministrationOnFollowerException.notALeader(
                  action,
                  s"Failed to $actionVerb the specified database '${runtimeStringValue(databaseName, params)}'",
                  error
                )
              case _ => error
            }
          ),
          source = sourcePlan,
          parameterTransformer = parameterTransformer
        )

    // DozerDB does not support sharded databases, so these shard assertions pass through to their source.
    case AssertNotInvalidActionOnShard(source, _, _, _) =>
      context => fullLogicalToExecutable.applyOrElse(source, throwCantCompile).apply(context)

    case AssertNotShardedDatabase(source, _, _, _) =>
      context => fullLogicalToExecutable.applyOrElse(source, throwCantCompile).apply(context)

    // STOP DATABASE foo: DozerDB marks the database offline; the system graph listener stops it.
    case StopDatabase(source: AdministrationCommandLogicalPlan, databaseName: DatabaseName) => context => {
        val nameFields: DatabaseNameFields = getDatabaseNameFields(
          "databaseName",
          databaseName
        )
        val nameValue: Value = nameFields.nameValue
        UpdatingSystemCommandExecutionPlan(
          "StopDatabase",
          normalExecutionEngine,
          securityAuthorizationHandler,
          s"""
             | MATCH (database:Database {name: $$`${nameFields.nameKey}`})
             | SET database.status = '${DatabaseStatus.Offline.stringValue()}',
             |     database.stopped_at = datetime(),
             |     database.started_at = null,
             |     database.updated_at = datetime()
             | RETURN database.name as name, database.currentStatus as status
    """.stripMargin,
          VirtualValues.map(
            Array(nameFields.nameKey),
            Array(nameValue)
          ),
          QueryHandler
            .handleNoResult(params => missingDatabase(source, databaseName, "stop", params))
            .handleError {
              case (error, params) =>
                CypherExecutionException.dbStop(runtimeStringValue(databaseName, params), error)
            },
          Some(fullLogicalToExecutable.applyOrElse(source, throwCantCompile).apply(context)),
          parameterTransformer =
            ParameterTransformer().generate(oneDatabaseAdministrationAtATime).convert(nameFields.nameConverter)
        )
      }

    // START DATABASE foo: DozerDB marks the database online; the system graph listener starts it.
    case StartDatabase(source: AdministrationCommandLogicalPlan, databaseName: DatabaseName) => context => {
        val nameFields: DatabaseNameFields = getDatabaseNameFields(
          "databaseName",
          databaseName
        )
        val nameValue: Value = nameFields.nameValue
        UpdatingSystemCommandExecutionPlan(
          "StartDatabase",
          normalExecutionEngine,
          securityAuthorizationHandler,
          s"""
             | MATCH (database:Database {name: $$`${nameFields.nameKey}`})
             | SET database.status = '${DatabaseStatus.Online.stringValue()}',
             |     database.stopped_at = null,
             |     database.started_at = datetime(),
             |     database.updated_at = datetime()
             | RETURN database.name as name, database.currentStatus as status
    """.stripMargin,
          VirtualValues.map(
            Array(nameFields.nameKey),
            Array(nameValue)
          ),
          QueryHandler
            .handleNoResult(params => missingDatabase(source, databaseName, "start", params))
            .handleError {
              case (error, params) =>
                CypherExecutionException.dbStart(runtimeStringValue(databaseName, params), error)
            },
          Some(fullLogicalToExecutable.applyOrElse(source, throwCantCompile).apply(context)),
          parameterTransformer =
            ParameterTransformer().generate(oneDatabaseAdministrationAtATime).convert(nameFields.nameConverter)
        )
      }

    // DROP DATABASE foo: remove the database nodes and record the deletion for the system graph listener.
    // The record identifies the deletion of the database's files, which is pending until the listener's drop
    // has recorded it as carried out.
    // Also the drop of CREATE OR REPLACE DATABASE, so the default database is refused here for both.
    // DROP DATABASE foo DUMP DATA: the record also says that the files are dumped before they are deleted, and
    // the command is refused, before anything is changed, while the dumps directory cannot be used.
    case DropDatabase(source, databaseName, additionalAction, _, _) => context => {
        val dumpData = additionalAction == org.neo4j.cypher.internal.ast.DumpData
        val nameFields: DatabaseNameFields = getDatabaseNameFields(
          "databaseName",
          databaseName
        )
        val parameterTransformer = ParameterTransformer()
          .generate(oneDatabaseAdministrationAtATime)
          .convert(nameFields.nameConverter)
        val defaultDatabaseName: String =
          new NormalizedDatabaseName(config.get(GraphDatabaseSettings.initial_default_database)).name()

        val notTheDefaultDatabase = UpdatingSystemCommandExecutionPlan(
          "EnsureNotDefaultDatabase",
          normalExecutionEngine,
          securityAuthorizationHandler,
          s"""
             | RETURN $$`${nameFields.nameKey}` AS name
    """.stripMargin,
          VirtualValues.map(
            Array(nameFields.nameKey),
            Array(nameFields.nameValue)
          ),
          QueryHandler
            .handleResult((_, name, _) => {
              val nameString = name.asInstanceOf[TextValue].stringValue()
              if (defaultDatabaseName == new NormalizedDatabaseName(nameString).name()) {
                throw org.dozerdb.security.NativeRolePolicy.invalid(
                  s"Failed to delete the specified database '$nameString': " +
                    "the default database cannot be dropped or replaced."
                )
              }
              Continue
            }),
          Some(fullLogicalToExecutable.applyOrElse(source, throwCantCompile).apply(context)),
          parameterTransformer = parameterTransformer
        )

        // A plain drop too: a store directory linked to files not the database's alone is refused before the commit.
        val filesCheckedBeforeCommit =
          UpdatingSystemCommandExecutionPlan(
            if (dumpData) "EnsureDumpsDirectory" else "EnsureOwnDirectories",
            normalExecutionEngine,
            securityAuthorizationHandler,
            s"""
               | RETURN $$`${nameFields.nameKey}` AS name
    """.stripMargin,
            VirtualValues.map(
              Array(nameFields.nameKey),
              Array(nameFields.nameValue)
            ),
            QueryHandler.handleResult((_, _, _) => Continue),
            Some(notTheDefaultDatabase),
            // The check runs where the user's security context is at hand, so the refusal names who was refused.
            parameterTransformer = ParameterTransformer((tx, securityContext, userParams) => {
              val nameValue =
                if (nameFields.wasParameter) nameFields.nameConverter(tx, userParams).get(nameFields.nameKey)
                else nameFields.nameValue
              val nameString = nameValue.asInstanceOf[TextValue].stringValue()
              try {
                DroppedStores.requireBeforeCommit(config, nameString, dumpData, tx)
              } catch {
                case unusable: java.io.IOException =>
                  refuseDrop(tx, securityContext, nameString, unusable, dumpData)
              }
              MapValue.EMPTY
            }).convert(nameFields.nameConverter)
          )
        val dumpRequest = if (dumpData) s", `${DroppedStoreDumps.DUMP_PROPERTY}`: true" else ""

        UpdatingSystemCommandExecutionPlan(
          "DropDatabase",
          normalExecutionEngine,
          securityAuthorizationHandler,
          s"""
             | MATCH (database:Database {name: $$`${nameFields.nameKey}`})
             | OPTIONAL MATCH (database)-[r]-()
             | OPTIONAL MATCH (databaseName:DatabaseName {name: $$`${nameFields.nameKey}`})
             | OPTIONAL MATCH (databaseName)-[r2]-()
             | DELETE r, database, r2, databaseName
             | WITH $$`${nameFields.nameKey}` as droppedName
             | CREATE (deletedDatabase:DeletedDatabase {name: droppedName, timestamp: timestamp(),
             |   `${DroppedStores.STORE_DELETION_PROPERTY}`: randomUUID()$dumpRequest})
             | RETURN droppedName
    """.stripMargin,
          VirtualValues.map(
            Array(nameFields.nameKey),
            Array(nameFields.nameValue)
          ),
          QueryHandler
            .handleError {
              case (error, params) =>
                CypherExecutionException.deleteEntityCause(
                  "database",
                  runtimeStringValue(databaseName, params),
                  error
                )
            },
          Some(filesCheckedBeforeCommit),
          parameterTransformer = parameterTransformer
        )
      }

    case create: CreateDatabase
      if create.databaseType != org.neo4j.cypher.internal.logical.plans.StandardDatabase || create.topology.nonEmpty =>
      _ =>
        throw org.dozerdb.security.NativeRolePolicy.invalid(
          "Unsupported composite, replica or distributed database topology"
        )

    case create: CreateDatabase if create.options != NoOptions =>
      _ =>
        throw org.dozerdb.security.NativeRolePolicy.invalid(
          "Unsupported database creation options; CDC transaction-log enrichment and remote seeding are not implemented"
        )

    // CREATE DATABASE foo: validate the name and create the database nodes; the system graph listener
    // creates and starts the database after commit.
    case CreateDatabase(source, databaseName, _, _, _, _, requestedLanguage) => context => {
        val defaultLanguage: String = requestedLanguage.getOrElse(
          DefaultSystemGraphComponent.cypherVersionFromConfig(config.get(GraphDatabaseSettings.default_language))
        ).persistedValue

        val nameFields = getNameFields(
          "databaseName",
          databaseName,
          valueMapper = nameString => {
            val normalizedDatabaseName: NormalizedDatabaseName = new NormalizedDatabaseName(nameString)
            try {
              DatabaseNameValidator.validateExternalDatabaseName(normalizedDatabaseName)
            } catch {
              case exception: IllegalArgumentException =>
                throw new InvalidArgumentException(
                  GqlHelper.get50N00(classOf[InvalidArgumentException].getSimpleName, exception.getMessage),
                  exception.getMessage
                )
            }
            normalizedDatabaseName.name
          }
        )

        val parameterTransformer = ParameterTransformer()
          .generate(oneDatabaseAdministrationAtATime)
          .convert(nameFields.nameConverter)

        UpdatingSystemCommandExecutionPlan(
          "CreateDatabase",
          normalExecutionEngine,
          securityAuthorizationHandler,
          s"""
             | CREATE (database:Database)<-[:TARGETS]-(:DatabaseName {displayName: $$`${nameFields.nameKey}`,
             | name: $$`${nameFields.nameKey}`, namespace: 'system-root', primary:true})
             | SET
             | database.access = 'READ_WRITE',
             | database.created_at = datetime(),
             | database.started_at = datetime(),
             | database.defaultLanguage = $$defaultLanguage,
             | database.store_random_id = $$storeRandomId,
             | database.name = $$`${nameFields.nameKey}`,
             | database.status = $$status,
             | database.uuid = randomUUID()
             | RETURN database.name as name, database.status as status, database.uuid as uuid
        """.stripMargin,
          VirtualValues.map(
            Array(nameFields.nameKey, "defaultLanguage", "storeRandomId", "status"),
            Array(
              nameFields.nameValue,
              Values.utf8Value(defaultLanguage),
              Values.longValue(ThreadLocalRandom.current().nextLong()),
              Values.stringValue(DatabaseStatus.Online.stringValue())
            )
          ),
          QueryHandler
            .handleError {
              case (error, params) =>
                val name = runtimeStringValue(databaseName, params)
                // The name was free when the command looked and is taken now.
                if (nameTaken(error)) DatabaseExistsHelper.failedCreateDatabaseBecauseAliasExists(name)
                else CypherExecutionException.createEntityCause("database", name, error)
            },
          Some(fullLogicalToExecutable.applyOrElse(source, throwCantCompile).apply(context)),
          parameterTransformer = parameterTransformer
        )
      }

    // Preserve deployment prohibitions independently of the caller's grants.
    case AssertManagementActionNotBlocked(command, actions) if managementBlocked(command, actions) =>
      _ =>
        throw org.dozerdb.security.NativeRolePolicy.invalid(s"$command is blocked by server configuration")

    // Self-service verifies the current native password; it needs no SET PASSWORDS privilege.
    case AssertManagementActionNotBlocked("ALTER CURRENT USER SET PASSWORD", _) => _ =>
        AuthorizationAndPredicateExecutionPlan(
          securityLog,
          (_, _) => Seq.empty,
          violationMessage = adminActionErrorMessage
        )

    // These plans have an AssertAllowedDatabaseAction or AssertCanAlterDatabase
    // carrying the real database scope. This deployment-blocking marker must not
    // add an unrelated DBMS-wide requirement before those authorization guards.
    case AssertManagementActionNotBlocked(command, _)
      if Set("START DATABASE", "STOP DATABASE", "ALTER DATABASE").contains(command) =>
      _ =>
        AuthorizationAndPredicateExecutionPlan(
          securityLog,
          (_, _) => Seq.empty,
          violationMessage = adminActionErrorMessage
        )

    // DozerDB checks the management privileges that community would otherwise skip.
    case AssertManagementActionNotBlocked(_, actions) => _ =>
        AuthorizationAndPredicateExecutionPlan(
          securityLog,
          (_, securityContext) =>
            actions.map(action =>
              (
                action,
                securityContext.allowsAdminAction(
                  new AdminActionOnResource(
                    ActionMapper.asKernelAction(action),
                    new DatabaseScope(""),
                    Segment.ALL
                  )
                )
              )
            ),
          violationMessage = adminActionErrorMessage
        )

    case EnsureNameIsNotAmbiguous(source, _, _) =>
      context => fullLogicalToExecutable.applyOrElse(source, throwCantCompile).apply(context)

    case AssertCanDropDatabase(
        source: PrivilegePlan,
        databaseName: DatabaseName,
        action: DbmsAction
      ) => context =>
        AuthorizationAndPredicateExecutionPlan(
          securityLog,
          (params, securityContext) =>
            Seq((
              action,
              securityContext.allowsAdminAction(
                new AdminActionOnResource(
                  ActionMapper.asKernelAction(action),
                  new DatabaseScope(new NormalizedDatabaseName(runtimeStringValue(databaseName, params)).name()),
                  Segment.ALL
                )
              )
            )),
          violationMessage = adminActionErrorMessage,
          source = getSource(Some(source), context)
        )

    case EnsureDatabaseSafeToDelete(
        source: AdministrationCommandLogicalPlan,
        databaseName: DatabaseName,
        _: DropDatabaseAliasAction,
        _
      ) => context =>
        val nameFields: DatabaseNameFields = getDatabaseNameFields(
          "databaseName",
          databaseName
        )
        val nameValue: Value = nameFields.nameValue

        UpdatingSystemCommandExecutionPlan(
          "EnsureDatabaseSafeToDelete",
          normalExecutionEngine,
          securityAuthorizationHandler,
          s"""
             | MATCH (database:Database {name: $$`${nameFields.nameKey}`}) RETURN database.name as name
        """.stripMargin,
          VirtualValues.map(
            Array(nameFields.nameKey),
            Array(nameValue)
          ),
          QueryHandler
            // CREATE OR REPLACE DATABASE of a database that does not exist creates it, as in Neo4j: the drop below
            // finds nothing to remove.
            .handleNoResult(params =>
              if (replacing(source)) Some(Continue) else missingDatabase(source, databaseName, "delete", params)
            )
            .handleResult((_, _, _) => Continue),
          Some(fullLogicalToExecutable.applyOrElse(source, throwCantCompile).apply(context)),
          parameterTransformer =
            ParameterTransformer().generate(oneDatabaseAdministrationAtATime).convert(nameFields.nameConverter)
        )

    case EnsureValidNonSystemDatabase(source, _, databaseName, action, _) => context =>
        val nameFields: DatabaseNameFields = getDatabaseNameFields(
          "databaseName",
          databaseName
        )
        val nameValue: Value = nameFields.nameValue

        UpdatingSystemCommandExecutionPlan(
          "EnsureValidNonSystemDatabase",
          normalExecutionEngine,
          securityAuthorizationHandler,
          s"""
             | MATCH (database:Database {name: $$`${nameFields.nameKey}`}) RETURN database.name as name
        """.stripMargin,
          VirtualValues.map(
            Array(nameFields.nameKey),
            Array(nameValue)
          ),
          QueryHandler
            .handleNoResult(params => missingDatabase(source, databaseName, action, params))
            .handleResult((_, name, _) => {
              val nameString = name.asInstanceOf[UTF8StringValue].stringValue()
              // If the nameString is the system database then throw an error
              if (NamedDatabaseId.SYSTEM_DATABASE_NAME.equalsIgnoreCase(nameString)) {
                throw CypherExecutionException.internalError(
                  "EnsureValidNonSystemDatabase",
                  "You can not delete the system database."
                )
              }
              Continue
            }),
          Some(fullLogicalToExecutable.applyOrElse(source, throwCantCompile).apply(context)),
          parameterTransformer =
            ParameterTransformer().generate(oneDatabaseAdministrationAtATime).convert(nameFields.nameConverter)
        )

    case EnsureValidNumberOfDatabases(source) => context =>
        UpdatingSystemCommandExecutionPlan(
          "EnsureValidNumberOfDatabases",
          normalExecutionEngine,
          securityAuthorizationHandler,
          s"""
             | MATCH (database:Database) RETURN count(database) as gdbCount
        """.stripMargin,
          VirtualValues.EMPTY_MAP,
          QueryHandler
            .handleResult((_, gdbCount, _) => {
              val gdbCountLong: Long = gdbCount.asInstanceOf[LongValue].longValue()
              if (gdbCountLong >= maximumGdbsAllowed) {
                val limitMessage = "You have reached the limit on the number of databases you can create."
                throw new DatabaseLimitReachedException(
                  GqlHelper.get50N00(classOf[DatabaseLimitReachedException].getSimpleName, limitMessage),
                  limitMessage
                )
              }
              Continue
            }),
          Some(fullLogicalToExecutable.applyOrElse(source, throwCantCompile).apply(context)),
          parameterTransformer = ParameterTransformer().generate(oneDatabaseAdministrationAtATime)
        )

    case DoNothingIfNotExists(source, command, entity, name, operation, valueMapper) => context =>
        val sourcePlan: Option[ExecutionPlan] =
          Some(fullLogicalToExecutable.applyOrElse(source, throwCantCompile).apply(context))
        DoNothingExecutionPlanner(normalExecutionEngine, securityAuthorizationHandler).planDoNothingIfNotExists(
          command,
          entity,
          name,
          valueMapper,
          operation,
          sourcePlan
        )

    case DoNothingIfExists(source, command, entity, name, valueMapper) => context =>
        val sourcePlan: Option[ExecutionPlan] =
          Some(fullLogicalToExecutable.applyOrElse(source, throwCantCompile).apply(context))
        DoNothingExecutionPlanner(normalExecutionEngine, securityAuthorizationHandler).planDoNothingIfExists(
          command,
          entity,
          name,
          valueMapper,
          sourcePlan
        )

    case DoNothingIfDatabaseNotExists(source, command, name, operation, databaseTypeFilter, false) => context =>
        val sourcePlan: Option[ExecutionPlan] =
          Some(thenLockDatabaseAdministration(
            fullLogicalToExecutable.applyOrElse(source, throwCantCompile).apply(context)
          ))
        DoNothingExecutionPlanner(normalExecutionEngine, securityAuthorizationHandler).planDoNothingIfDatabaseNotExists(
          command,
          name,
          operation,
          sourcePlan,
          databaseTypeFilter,
          context
        )

    case DoNothingIfDatabaseNotExists(source, command, name, operation, databaseTypeFilter, true) => context =>
        val sourcePlan: Option[ExecutionPlan] =
          Some(thenLockDatabaseAdministration(
            fullLogicalToExecutable.applyOrElse(source, throwCantCompile).apply(context)
          ))
        DoNothingExecutionPlanner(
          normalExecutionEngine,
          securityAuthorizationHandler
        ).planDoNothingIfDatabaseNotExistsUpdateContext(
          command,
          name,
          operation,
          sourcePlan,
          databaseTypeFilter,
          context
        )

    case DoNothingIfDatabaseExists(source, command, name, databaseTypeFilter) => context =>
        val sourcePlan: Option[ExecutionPlan] =
          Some(thenLockDatabaseAdministration(
            fullLogicalToExecutable.applyOrElse(source, throwCantCompile).apply(context)
          ))
        DoNothingExecutionPlanner(normalExecutionEngine, securityAuthorizationHandler).planDoNothingIfDatabaseExists(
          command,
          name,
          sourcePlan,
          databaseTypeFilter,
          context
        )

    // Ensure that the role or user exists before being dropped
    case EnsureNodeExists(source, command, entity, name, valueMapper, extraFilter, labelDescription, action) =>
      context =>
        val sourcePlan: Option[ExecutionPlan] =
          Some(fullLogicalToExecutable.applyOrElse(source, throwCantCompile).apply(context))
        EnsureNodeExistsExecutionPlanner(normalExecutionEngine, securityAuthorizationHandler)
          .planEnsureNodeExists(command, entity, name, valueMapper, extraFilter, labelDescription, action, sourcePlan)

    // SUPPORT PROCEDURES (need to be cleared before here)
    case SystemProcedureCall(call, returns, _, checkCredentialsExpired) => context =>
        SystemProcedureCallPlanner(normalExecutionEngine, securityAuthorizationHandler).planSystemProcedureCall(
          context.runtimeContext.cypherVersion,
          call,
          returns,
          checkCredentialsExpired
        )

    case CheckNativeAuthentication(source) => context =>
        val usernameKey = internalKey("username")
        val nativeAuth = internalKey("nativelyAuthenticated")

        def currentUser(p: MapValue): String = p.get(usernameKey).asInstanceOf[TextValue].stringValue()

        val sourcePlan: Option[ExecutionPlan] =
          source.map(fullLogicalToExecutable.applyOrElse(_, throwCantCompile).apply(context))

        UpdatingSystemCommandExecutionPlan(
          "CheckNativeAuthentication",
          normalExecutionEngine,
          securityAuthorizationHandler,
          s"RETURN $$`$nativeAuth` AS nativelyAuthenticated",
          MapValue.EMPTY,
          QueryHandler
            .handleError {
              case (error: HasStatus, p) if error.status() == Status.Cluster.NotALeader =>
                new SecurityExceptionLogger(securityLog).logAndGet(
                  DatabaseAdministrationOnFollowerException.notALeader(
                    "ALTER CURRENT USER SET PASSWORD",
                    s"User '${currentUser(p)}' failed to alter their own password",
                    error
                  )
                )
              case (error: Neo4jException, _) => error
              case (error, p) =>
                new SecurityExceptionLogger(securityLog).logAndGet(
                  CypherExecutionException.alterOwnPassword(currentUser(p), error)
                )
            }
            .handleResult((_, value, _) => {
              if (value eq BooleanValue.TRUE) Continue
              else ThrowException(AuthorizationViolationException.alterCurrentUserNotAllowed())
            }),
          parameterTransformer = ParameterTransformer((_, securityContext, _) =>
            VirtualValues.map(
              Array(nativeAuth, usernameKey),
              Array(
                Values.booleanValue(securityContext.nativelyAuthenticated()),
                Values.utf8Value(securityContext.subject().executingUser())
              )
            )
          ),
          source = sourcePlan,
          checkCredentialsExpired = false
        )

    // Non-administration commands that are allowed on system database, e.g. SHOW PROCEDURES
    case AllowedNonAdministrationCommands(statement, _) => context =>
        SystemCommandExecutionPlan(
          "AllowedNonAdministrationCommand",
          normalExecutionEngine,
          securityAuthorizationHandler,
          QueryRenderer.render(statement),
          MapValue.EMPTY,
          // If we have a non admin command executing in the system database, forbid it to make reads / writes
          // from the system graph. This is to prevent queries such as SHOW PROCEDURES YIELD * RETURN ()--()
          // from leaking nodes from the system graph: the ()--() would return empty results
          modeConverter = s => s.withMode(new RestrictedAccessMode(s.mode(), StaticAccessMode.ACCESS)),
          // While running against system will override most pre-parser options.
          // However, we shouldn't override the Cypher version,
          // so let's pass through the relevant Cypher version.
          cypherVersion = context.runtimeContext.cypherVersion
        )

    // Ignore the log command in community
    // The planner marks an administration command for the security log with its text, password literals already
    // replaced. It is written when the command is executed, before its own checks, as an attempt.
    case LogSystemCommand(source, command) => context =>
        val inner = fullLogicalToExecutable.applyOrElse(source, throwCantCompile).apply(context)
        new DelegatingExecutionPlan(inner) {
          override def run(
            queryContext: org.neo4j.cypher.internal.runtime.QueryContext,
            executionMode: org.neo4j.cypher.internal.runtime.ExecutionMode,
            params: MapValue,
            prePopulateResults: Boolean,
            input: org.neo4j.cypher.internal.runtime.InputDataStream,
            subscriber: org.neo4j.kernel.impl.query.QuerySubscriber
          ): org.neo4j.cypher.result.RuntimeResult = {
            if (authEnabled && executionMode != org.neo4j.cypher.internal.runtime.ExplainMode)
              evidenceLog.command(queryContext.transactionalContext.securityContext, command)
            inner.run(queryContext, executionMode, params, prePopulateResults, input, subscriber)
          }
        }
  }

  override def isApplicableAdministrationCommand(logicalPlanArg: LogicalPlan): Boolean = {
    val logicalPlan = logicalPlanArg match {
      // Ignore the log command in community
      case LogSystemCommand(source, _) => source
      case plan                        => plan
    }
    logicalToExecutable.isDefinedAt(logicalPlan)
  }
}

object DozerDbAdministrationCommandRuntime {

  def emptyLogicalToExecutable: PartialFunction[LogicalPlan, AdministrationCommandRuntimeContext => ExecutionPlan] =
    new PartialFunction[LogicalPlan, AdministrationCommandRuntimeContext => ExecutionPlan] {
      override def isDefinedAt(x: LogicalPlan): Boolean = false

      override def apply(v1: LogicalPlan): AdministrationCommandRuntimeContext => ExecutionPlan = ???
    }
}
