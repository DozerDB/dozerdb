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

import org.dozerdb.security.ForwardingLog
import org.dozerdb.security.OperatorText
import org.dozerdb.security.SecurityEvidenceLog
import org.neo4j.configuration.GraphDatabaseSettings
import org.neo4j.cypher.internal.logical.plans.LogicalPlan
import org.neo4j.cypher.internal.logical.plans.TerminateTransactions
import org.neo4j.cypher.internal.options.CypherRuntimeOption
import org.neo4j.cypher.internal.plandescription.Argument
import org.neo4j.cypher.internal.runtime.ExecutionMode
import org.neo4j.cypher.internal.runtime.InputDataStream
import org.neo4j.cypher.internal.runtime.QueryContext
import org.neo4j.cypher.internal.runtime.interpreted.DelegatingQueryContext
import org.neo4j.cypher.internal.runtime.interpreted.commands.showcommands.TransactionId
import org.neo4j.cypher.internal.util.InternalNotification
import org.neo4j.cypher.internal.util.attribution.Id
import org.neo4j.cypher.result.QueryProfile
import org.neo4j.cypher.result.RuntimeResult
import org.neo4j.graphdb.QueryStatistics
import org.neo4j.internal.kernel.api.security.AdminActionOnResource
import org.neo4j.internal.kernel.api.security.PrivilegeAction
import org.neo4j.internal.kernel.api.security.UserSegment
import org.neo4j.kernel.impl.api.TransactionRegistry
import org.neo4j.kernel.impl.query.QuerySubscriber
import org.neo4j.kernel.impl.query.TransactionalContext.DatabaseMode
import org.neo4j.logging.InternalLog
import org.neo4j.logging.InternalLogProvider
import org.neo4j.values.virtual.MapValue

import java.util.concurrent.atomic.AtomicReference

import scala.annotation.tailrec
import scala.jdk.CollectionConverters.CollectionHasAsScala
import scala.util.control.NonFatal

/**
 * Writes a TERMINATE TRANSACTIONS that targets another user's transactions to the security log. Neo4j 5.26 offers no
 * hook to replace the host command, so the host command runs unchanged against a query context that reads the
 * evaluated transaction IDs from the host's own announcement of the request, which the pinned command writes before
 * it reads the transaction registry. Expressions, result columns, privilege checks and termination semantics stay
 * host-owned; nothing is checked or refused here.
 */
private[internal] object DozerDbTerminationRuntime {

  /** The pinned host command's announcement: format, then the calling user and the bracketed, comma-separated IDs. */
  private val announcement = "User %s trying to terminate transactions: %s."

  /** The pinned host command's line for each transaction it marked: format, then the calling user and the ID. */
  private val terminated = "User %s terminated transaction %s."

  def getRuntime(option: CypherRuntimeOption, strict: Boolean): CypherRuntime[RuntimeContext] = {
    val host = CommunityRuntimeFactory.getRuntime(option, strict)
    new CypherRuntime[RuntimeContext] {
      override def compileToExecutable(query: LogicalQuery, context: RuntimeContext, mode: DatabaseMode)
        : ExecutionPlan = {
        val plan = host.compileToExecutable(query, context, mode)
        if (query.logicalPlan.folder.treeExists { case _: TerminateTransactions => true }) new Logged(plan) else plan
      }
      override def name: String = host.name
      override def correspondingRuntimeOption: Option[CypherRuntimeOption] = host.correspondingRuntimeOption
    }
  }

  final private class Logged(host: ExecutionPlan) extends ExecutionPlan {

    override def run(
      queryContext: QueryContext,
      executionMode: ExecutionMode,
      params: MapValue,
      prePopulateResults: Boolean,
      input: InputDataStream,
      subscriber: QuerySubscriber
    ): RuntimeResult = {
      if (!queryContext.getConfig.get(GraphDatabaseSettings.auth_enabled))
        return host.run(queryContext, executionMode, params, prePopulateResults, input, subscriber)
      val observing = new Observing(queryContext)

      /**
       * Runs a step of the host's query. A failure ends the query: its lines say `FAILED` and the host's own
       * throwable is rethrown. Nothing is written while the JVM is failing, and a fatal error outranks the host's
       * failure.
       */
      def observed[T](body: => T): T =
        try body
        catch {
          case fatal: VirtualMachineError => observing.abandon(); throw fatal
          case failure: Throwable =>
            try observing.settle(Some(failure))
            catch {
              case fatal: VirtualMachineError => fatal.addSuppressed(failure); throw fatal
              case alsoFailing: Throwable     => failure.addSuppressed(alsoFailing)
            }
            throw failure
        }
      val result = observed(host.run(observing, executionMode, params, prePopulateResults, input, subscriber))
      new RuntimeResult {

        /** Ends the query: the line says `FAILED` when the host's own ending throws. */
        private def ended(body: => Unit): Unit = {
          observed(body)
          observing.settle(None)
        }
        override def hasServedRows: Boolean = result.hasServedRows
        override def fieldNames(): Array[String] = result.fieldNames()
        override def consumptionState(): RuntimeResult.ConsumptionState = result.consumptionState()
        override def queryStatistics(): QueryStatistics = result.queryStatistics()
        override def queryProfile(): QueryProfile = result.queryProfile()
        override def close(): Unit = ended(result.close())
        override def notifications(): java.util.Set[InternalNotification] = result.notifications()
        override def getErrorOrNull: Throwable = result.getErrorOrNull
        override def awaitCleanup(): Unit = result.awaitCleanup()
        override def request(numberOfRecords: Long): Unit = observed(result.request(numberOfRecords))
        override def cancel(): Unit = ended(result.cancel())
        override def await(): Boolean = observed(result.await())
        override def heapHighWaterMark(): Long = result.heapHighWaterMark()
      }
    }

    override def threadSafeExecutionResources(): Option[ResourceManagerFactory] = host.threadSafeExecutionResources()
    override def runtimeName: RuntimeName = host.runtimeName
    override def metadata: Seq[Argument] = host.metadata
    override def operatorMetadata: Id => Seq[Argument] = host.operatorMetadata
    override def notifications: Set[InternalNotification] = host.notifications
    override def rewrittenPlan: Option[LogicalPlan] = host.rewrittenPlan
    override def batchSize: Option[Int] = host.batchSize

    override def internalPlanDescriptionRewriter: Option[plandescription.rewrite.InternalPlanDescriptionRewriter] =
      host.internalPlanDescriptionRewriter
  }

  /** The announced targets that still need their line: those named, and those that could not be resolved. */
  final private case class Pending(named: Seq[String], unresolved: Seq[String]) {
    def isEmpty: Boolean = named.isEmpty && unresolved.isEmpty
  }

  private val nothingPending = Pending(Seq.empty, Seq.empty)

  /**
   * What the query's observer holds: the targets of the latest announcement, the query's end (with its failure when
   * it failed), or a query given up because the JVM is failing, for which nothing more is written.
   */
  sealed private trait State
  final private case class Announced(targets: Pending) extends State
  final private case class Ended(failure: Option[Throwable]) extends State
  private case object Abandoned extends State

  final private class Observing(host: QueryContext) extends DelegatingQueryContext(host) {
    private val authority = host.transactionalContext.securityContext

    /**
     * Changed only by compare-and-set, as the host's announcement and the query's end can run on different threads:
     * each announced set of targets is written exactly once, by whichever comes second, unless the query is
     * abandoned.
     */
    private val state = new AtomicReference[State](Announced(nothingPending))

    override def logProvider: InternalLogProvider = {
      val provider = host.logProvider
      new InternalLogProvider {
        override def getLog(loggingClass: Class[_]): InternalLog = announcing(provider.getLog(loggingClass))
        override def getLog(name: String): InternalLog = announcing(provider.getLog(name))

        override def getLog(target: org.neo4j.logging.log4j.LoggerTarget): InternalLog =
          announcing(provider.getLog(target))
      }
    }

    private def announcing(log: InternalLog): InternalLog = new ForwardingLog(log) {

      override def info(format: String, arguments: AnyRef*): Unit = {
        if (format == announcement && arguments.length == 2)
          arguments(1) match {
            case ids: String => announced(ids)
            case _           =>
          }
        // Both host lines name the caller first, as the provider gave the name: an operator reads it escaped.
        if ((format == announcement || format == terminated) && arguments.length == 2)
          arguments(0) match {
            case user: String => super.info(format, OperatorText.escape(user), arguments(1))
            case _            => super.info(format, arguments: _*)
          }
        else super.info(format, arguments: _*)
      }
    }

    /**
     * Runs where the host command announces the request, before it reads the transaction registry. The targets of
     * an earlier request are written as completed; a query that has already ended has its targets written at once.
     */
    private def announced(ids: String): Unit = {
      val requested =
        try targets(ids)
        catch { case NonFatal(_) => nothingPending } // Describing the request for the log never fails the command.
      @tailrec def install(): Unit = state.get match {
        case Abandoned      =>
        case Ended(failure) => write(requested, failure)
        case current @ Announced(earlier) =>
          if (state.compareAndSet(current, Announced(requested))) write(earlier, None) else install()
      }
      install()
    }

    /**
     * Each requested transaction that belongs to another user and that the caller may terminate, and each ID whose
     * transaction could not be looked up. A request with a malformed ID names nothing: the host parses every ID
     * before it terminates any, so it terminates none.
     */
    private def targets(announced: String): Pending = {
      if (!announced.startsWith("[") || !announced.endsWith("]")) return nothingPending
      val ids =
        try announced.substring(1, announced.length - 1).split(", ").toSeq.map(TransactionId.parse)
        catch { case NonFatal(_) => return nothingPending }
      val named = Seq.newBuilder[String]
      val unresolved = Seq.newBuilder[String]
      ids.foreach { id =>
        try {
          if (anotherUsersTransaction(id)) named += id.toString
        } catch { case NonFatal(_) => unresolved += id.toString }
      }
      Pending(named.result().distinct.sorted, unresolved.result().distinct.sorted)
    }

    private def anotherUsersTransaction(id: TransactionId): Boolean = {
      val database = host.getDatabaseContextProvider.getDatabaseContext(id.database.name)
      // As the host: a database that has not started since the server started has no transactions.
      if (database.isEmpty || database.get.dependencies == null) return false
      database.get.dependencies.resolveDependency(classOf[TransactionRegistry]).executingTransactions.asScala
        .exists(handle =>
          handle.getTransactionSequenceNumber == id.internalId && !handle.isClosing &&
            !authority.subject.hasUsername(handle.subject.executingUser()) &&
            authority.allowsAdminAction(new AdminActionOnResource(
              PrivilegeAction.TERMINATE_TRANSACTION,
              new AdminActionOnResource.DatabaseScope(id.database.name),
              new UserSegment(handle.subject.executingUser())
            )).allowsAccess
        )
    }

    /** The query ended, with `failure` when it failed: writes the announced targets, once. */
    def settle(failure: Option[Throwable]): Unit = {
      @tailrec def end(): Unit = state.get match {
        case Ended(_) | Abandoned =>
        case current @ Announced(targets) =>
          if (state.compareAndSet(current, Ended(failure))) write(targets, failure) else end()
      }
      end()
    }

    /**
     * The JVM is failing: the announced targets are dropped unwritten, so that a later `close` or `cancel` cannot
     * write `COMPLETED` for a query that died.
     */
    def abandon(): Unit = {
      @tailrec def end(): Unit = state.get match {
        case Ended(_) | Abandoned =>
        case current: Announced   => if (!state.compareAndSet(current, Abandoned)) end()
      }
      end()
    }

    private def write(targets: Pending, failure: Option[Throwable]): Unit = {
      if (targets.isEmpty) return
      try {
        val log = host.getDatabaseContextProvider.getDatabaseContext(host.transactionalContext.databaseId)
          .orElseThrow().dependencies.resolveDependency(classOf[SecurityEvidenceLog])
        val correlation = new SecurityEvidenceLog.Correlation(
          host.transactionalContext.userTransactionId,
          "query-" + host.transactionalContext.kernelExecutingQuery.id
        )
        val outcome = if (failure.isEmpty) SecurityEvidenceLog.COMPLETED else SecurityEvidenceLog.FAILED
        def written(ids: Seq[String], why: String): Unit =
          lines(ids).foreach(line =>
            log.action("TERMINATE_TRANSACTIONS", line, outcome, why, authority, correlation)
          )
        written(targets.named, if (failure.isEmpty) null else "EFFECTS_POSSIBLE")
        written(targets.unresolved, "TARGETS_UNRESOLVED")
      } catch {
        case NonFatal(unwritten) => // A line that cannot be written never fails the command.
          try host.logProvider.getLog(getClass).warn(
              "A security log line could not be written: " + unwritten.getClass.getName
            )
          catch { case NonFatal(_) => }
      }
    }
  }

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
