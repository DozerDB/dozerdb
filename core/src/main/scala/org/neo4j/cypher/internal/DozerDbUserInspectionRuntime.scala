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

import org.neo4j.cypher.internal.logical.plans.LogicalPlan
import org.neo4j.cypher.internal.logical.plans.ShowCurrentUser
import org.neo4j.cypher.internal.options.CypherRuntimeOption
import org.neo4j.cypher.internal.physicalplanning.PhysicalPlan
import org.neo4j.cypher.internal.runtime.ClosingIterator
import org.neo4j.cypher.internal.runtime.CypherRow
import org.neo4j.cypher.internal.runtime.interpreted.commands.convert.ExpressionConverters
import org.neo4j.cypher.internal.runtime.interpreted.commands.showcommands.Command
import org.neo4j.cypher.internal.runtime.interpreted.commands.showcommands.ShowCurrentUserCommunityCommand
import org.neo4j.cypher.internal.runtime.interpreted.pipes.CommandPipe
import org.neo4j.cypher.internal.runtime.interpreted.pipes.Pipe
import org.neo4j.cypher.internal.runtime.interpreted.pipes.PipeMapper
import org.neo4j.cypher.internal.runtime.interpreted.pipes.QueryState
import org.neo4j.cypher.internal.util.CancellationChecker
import org.neo4j.internal.kernel.api.security.AdminActionOnResource
import org.neo4j.internal.kernel.api.security.PermissionState
import org.neo4j.internal.kernel.api.security.PrivilegeAction
import org.neo4j.internal.kernel.api.security.Segment
import org.neo4j.values.AnyValue
import org.neo4j.values.storable.Values
import org.neo4j.values.virtual.VirtualValues

import scala.collection.immutable.ArraySeq
import scala.jdk.CollectionConverters.SetHasAsScala

/** Overrides only self inspection; expression planning, filtering and all other operators remain upstream. */
private[internal] object DozerDbUserInspectionRuntime {

  def canSeeTags(context: org.neo4j.internal.kernel.api.security.SecurityContext): Boolean =
    context.allowsAdminAction(new AdminActionOnResource(
      PrivilegeAction.SHOW_USER_METADATA,
      AdminActionOnResource.DatabaseScope.ALL,
      Segment.ALL
    )) == PermissionState.EXPLICIT_GRANT

  private def mapper(delegate: PipeMapper): PipeMapper = new PipeMapper {
    override def onBeginMap(plan: LogicalPlan, checker: CancellationChecker, nested: Boolean): Unit =
      delegate.onBeginMap(plan, checker, nested)
    override def onOneChildPlan(plan: LogicalPlan, source: Pipe): Pipe = delegate.onOneChildPlan(plan, source)
    override def onTwoChildPlan(plan: LogicalPlan, lhs: Pipe, rhs: Pipe): Pipe = delegate.onTwoChildPlan(plan, lhs, rhs)
    override def onLeaf(plan: LogicalPlan): Pipe = plan match {
      case show: ShowCurrentUser => CommandPipe(new Command(show.defaultColumns, show.yieldColumns) {
          override protected def originalNameRows(state: QueryState, baseRow: CypherRow)
            : ClosingIterator[Map[String, AnyValue]] = {
            mustRunOnSystemCheck(state.query, "SHOW CURRENT USER")
            val context = state.query.transactionalContext.securityContext
            val name = context.subject().executingUser()
            if (name.isEmpty) ClosingIterator.empty
            else {
              val permittedTags = canSeeTags(context)
              val columns = if (permittedTags) requestedColumnsNames else requestedColumnsNames.filterNot(_ == "tags")
              val (change, tags, suspended, home) =
                ShowCurrentUserCommunityCommand.getUserColumnValues(name, columns, state.query)
              val values: Map[String, AnyValue] = Map(
                "user" -> Values.stringValue(name),
                "roles" -> VirtualValues.list(context.roles().asScala.toSeq.sorted.map(Values.stringValue): _*),
                "passwordChangeRequired" -> change.map(Values.booleanValue).getOrElse(Values.NO_VALUE),
                "suspended" -> Values.booleanValue(suspended),
                "home" -> home.map(Values.stringValue).getOrElse(Values.NO_VALUE),
                "tags" -> (if (permittedTags) VirtualValues.list(tags.map(Values.stringValue): _*) else Values.NO_VALUE)
              )
              ClosingIterator(values.view.filterKeys(requestedColumnsNames.contains).toMap)
            }
          }
        })(show.id)
      case termination: org.neo4j.cypher.internal.logical.plans.TerminateTransactions =>
        delegate.onLeaf(termination) match {
          case pipe: CommandPipe => pipe.command match {
              case command: org.neo4j.cypher.internal.runtime.interpreted.commands.showcommands.TerminateTransactionsCommand =>
                CommandPipe(
                  new org.neo4j.cypher.internal.runtime.interpreted.commands.showcommands.LoggedTerminationCommand(
                    command
                  )
                )(termination.id)
              case _ => throw new IllegalStateException("Unclassified termination command")
            }
          case _ => throw new IllegalStateException("Unclassified termination runtime")
        }
      case other => delegate.onLeaf(other)
    }
  }

  private val interpreted = new InterpretedRuntime[RuntimeContext] {
    override protected def getFallbackPipeMapper(fallback: PipeMapper): PipeMapper = mapper(fallback)
  }

  private val slotted = new SlottedRuntime[RuntimeContext] {
    override protected def getFallbackPipeMapper(
      fallback: PipeMapper,
      physicalPlan: PhysicalPlan,
      converters: ExpressionConverters
    ): PipeMapper = mapper(fallback)
  }

  def getRuntime(option: CypherRuntimeOption, strict: Boolean): CypherRuntime[RuntimeContext] = option match {
    case CypherRuntimeOption.legacy =>
      new FallbackRuntime(ArraySeq(CommunitySchemaCommandRuntime, interpreted), option)
    case CypherRuntimeOption.default | CypherRuntimeOption.slotted | CypherRuntimeOption.interpreted =>
      new FallbackRuntime(ArraySeq(CommunitySchemaCommandRuntime, slotted), option)
    case _ if strict => CommunityRuntimeFactory.getRuntime(option, strict)
    case _ => new FallbackRuntime(ArraySeq(UnknownRuntime(option.name), CommunitySchemaCommandRuntime, slotted), option)
  }
}
