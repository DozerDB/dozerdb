/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.neo4j.cypher.internal.runtime.interpreted.commands.showcommands

import org.dozerdb.security.SecurityEvidenceLog
import org.neo4j.configuration.GraphDatabaseSettings
import org.neo4j.cypher.internal.runtime.ClosingIterator
import org.neo4j.cypher.internal.runtime.CypherRow
import org.neo4j.cypher.internal.runtime.interpreted.commands.expressions.Literal
import org.neo4j.cypher.internal.runtime.interpreted.pipes.QueryState
import org.neo4j.internal.kernel.api.security.AdminActionOnResource
import org.neo4j.internal.kernel.api.security.PrivilegeAction
import org.neo4j.internal.kernel.api.security.UserSegment
import org.neo4j.values.AnyValue
import org.neo4j.values.storable.Values
import org.neo4j.values.virtual.VirtualValues

import scala.util.control.NonFatal

/**
 * Compose the host command so expressions, result columns and termination semantics remain host-owned. Terminating
 * another user's transactions is written to the security log; nothing is checked or refused here.
 */
final class LoggedTerminationCommand(delegate: TerminateTransactionsCommand)
    extends Command(delegate.columns, delegate.yieldColumns) {

  import LoggedTerminationCommand.Pending
  import LoggedTerminationCommand.lines
  import LoggedTerminationCommand.nothingPending

  override protected def originalNameRows(state: QueryState, row: CypherRow): ClosingIterator[Map[String, AnyValue]] = {
    if (!state.query.getConfig.get(GraphDatabaseSettings.auth_enabled)) return delegate.originalNameRows(state, row)
    // Evaluate the requested identifiers once: the log names what the command was given.
    val names = Command.extractNames(delegate.givenIds, state, row, "TERMINATE TRANSACTIONS", delegate.cypherVersion)
    val stable = delegate.copy(givenIds =
      Some(Literal(VirtualValues.list(names.map(name =>
        if (name == null) Values.NO_VALUE else Values.stringValue(name)
      ).toSeq: _*)))
    )
    val requested =
      try targets(names.filter(_ != null).toSeq, state)
      catch { case NonFatal(_) => nothingPending } // Describing the request for the log never fails the command.
    if (requested.isEmpty) return stable.originalNameRows(state, row)
    // The host terminates inside this call, so the lines are written when it returns or throws.
    val result =
      try stable.originalNameRows(state, row)
      catch {
        case fatal: VirtualMachineError => throw fatal // The JVM is failing: nothing is written.
        case failure: Throwable         =>
          // The host's failure is what the client sees, unless the write fails fatally: a fatal error outranks it.
          try write(requested, Some(failure), state)
          catch {
            case fatal: VirtualMachineError => fatal.addSuppressed(failure); throw fatal
            case alsoFailing: Throwable     => failure.addSuppressed(alsoFailing)
          }
          throw failure
      }
    write(requested, None, state)
    result
  }

  /**
   * Each requested transaction that belongs to another user and that the caller may terminate, and each ID whose
   * transaction could not be looked up. A request with a malformed ID names nothing: the host parses every ID
   * before it terminates any, so it terminates none.
   */
  private def targets(names: Seq[String], state: QueryState): Pending = {
    val ids =
      try names.map(TransactionId.parse)
      catch { case NonFatal(_) => return nothingPending }
    val named = Seq.newBuilder[String]
    val unresolved = Seq.newBuilder[String]
    ids.foreach { id =>
      try {
        if (anotherUsersTransaction(id, state)) named += id.toString
      } catch { case NonFatal(_) => unresolved += id.toString }
    }
    Pending(named.result().distinct.sorted, unresolved.result().distinct.sorted)
  }

  private def anotherUsersTransaction(id: TransactionId, state: QueryState): Boolean = {
    val authority = state.query.transactionalContext.securityContext
    val database = state.query.getDatabaseContextProvider.getDatabaseContext(id.database.name)
    // The host's helper treats a database that has not started since the server started as having no transactions.
    database.isPresent && TransactionCommandHelper.getExecutingTransactions(database.get).exists(handle =>
      handle.getTransactionSequenceNumber == id.internalId && !handle.isClosing &&
        !authority.subject.hasUsername(handle.subject.executingUser()) &&
        authority.allowsAdminAction(new AdminActionOnResource(
          PrivilegeAction.TERMINATE_TRANSACTION,
          new AdminActionOnResource.DatabaseScope(id.database.name),
          new UserSegment(handle.subject.executingUser())
        )).allowsAccess
    )
  }

  /** The host command ended, with `failure` when it threw: writes the requested targets, once. */
  private def write(targets: Pending, failure: Option[Throwable], state: QueryState): Unit =
    try {
      val context = state.query.transactionalContext
      val log = state.query.getDatabaseContextProvider.getDatabaseContext(context.databaseId)
        .orElseThrow().dependencies.resolveDependency(classOf[SecurityEvidenceLog])
      val correlation =
        new SecurityEvidenceLog.Correlation(context.userTransactionId, "query-" + context.kernelExecutingQuery.id)
      val outcome = if (failure.isEmpty) SecurityEvidenceLog.COMPLETED else SecurityEvidenceLog.FAILED
      def written(ids: Seq[String], why: String): Unit =
        lines(ids).foreach(line =>
          log.action("TERMINATE_TRANSACTIONS", line, outcome, why, context.securityContext, correlation)
        )
      written(targets.named, if (failure.isEmpty) null else "EFFECTS_POSSIBLE")
      written(targets.unresolved, "TARGETS_UNRESOLVED")
    } catch {
      case NonFatal(unwritten) => // A line that cannot be written never fails the command.
        try state.query.logProvider.getLog(getClass).warn(
            "A security log line could not be written: " + unwritten.getClass.getName
          )
        catch { case NonFatal(_) => }
    }
}

object LoggedTerminationCommand {

  /** The requested targets that need their line: those named, and those that could not be resolved. */
  final private case class Pending(named: Seq[String], unresolved: Seq[String]) {
    def isEmpty: Boolean = named.isEmpty && unresolved.isEmpty
  }

  private val nothingPending = Pending(Seq.empty, Seq.empty)

  /** The IDs joined with commas, split so that no line is longer than the security log writes whole. */
  private def lines(ids: Seq[String]): Seq[String] = {
    val lines = Seq.newBuilder[String]
    val line = new StringBuilder
    ids.foreach { id =>
      if (line.nonEmpty && line.length + 1 + id.length > SecurityEvidenceLog.FIELD_LIMIT) {
        lines += line.toString
        line.clear()
      }
      if (line.nonEmpty) line.append(',')
      line.append(id)
    }
    if (line.nonEmpty) lines += line.toString
    lines.result()
  }
}
