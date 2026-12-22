/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.neo4j.kernel.impl.database;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.ConcurrentHashMap;
import org.dozerdb.test.WaitLimit;
import org.junit.jupiter.api.Test;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.graphdb.GraphDatabaseService;
import org.neo4j.harness.DozerDbBuilders;
import org.neo4j.procedure.Context;
import org.neo4j.procedure.Name;
import org.neo4j.procedure.Procedure;

class DerivedAuthorizationIntegrationTest {
    private static final String PASSWORD = "derived-password-123";
    private static final ConcurrentHashMap<String, GraphDatabaseService> CAPTURED = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Barrier> BARRIERS = new ConcurrentHashMap<>();

    /**
     * What a client sees once the authorization of its open transaction ends: the server ends that transaction, so
     * its next statement fails as expired and nothing it wrote is kept.
     */
    @Test
    void anOpenClientTransactionIsEndedWhenItsAccountIsSuspended() {
        try (var fixture = new Fixture();
                var graph = fixture.worker.session(SessionConfig.forDatabase("neo4j"))) {
            var open = graph.beginTransaction();
            open.run("CREATE (:BeforeSuspension)").consume();
            fixture.policy("ALTER USER worker SET STATUS SUSPENDED");
            var ended = assertThrows(
                    org.neo4j.driver.exceptions.Neo4jException.class,
                    () -> open.run("MATCH (n) RETURN count(n) AS count").consume());
            assertEquals("Neo.ClientError.Security.AuthorizationExpired", ended.code(), ended.getMessage());
            open.close();
            assertEquals(0, fixture.nodeCount());
        }
    }

    @Test
    void capturedProcedureCannotResurrectAfterSuspensionAndReactivation() {
        String capture = java.util.UUID.randomUUID().toString();
        try (var fixture = new Fixture();
                var graph = fixture.worker.session(SessionConfig.forDatabase("neo4j"))) {
            graph.run("CALL derived.capture($key)", java.util.Map.of("key", capture))
                    .consume();
            var captured = CAPTURED.remove(capture);
            assertNotNull(captured);
            fixture.policy("ALTER USER worker SET STATUS SUSPENDED");
            fixture.policy("ALTER USER worker SET STATUS ACTIVE");
            assertThrows(org.neo4j.graphdb.security.AuthorizationViolationException.class, () -> {
                try (var stale = captured.beginTx()) {
                    stale.createNode();
                    stale.commit();
                }
            });
            graph.run("CREATE (:FreshAdmission)").consume();
            assertEquals(1, fixture.nodeCount());
        } finally {
            CAPTURED.remove(capture);
        }
    }

    @Test
    void derivedAdmissionIsRefusedAfterRevocationWhileTheAdmittedSnapshotStaysImmutable() throws Exception {
        try (var fixture = new Fixture();
                var parent = fixture.api()
                        .beginTransaction(
                                org.neo4j.kernel.api.KernelTransaction.Type.EXPLICIT, fixture.login("worker"))) {
            var admitted = (org.dozerdb.security.NativeSecurityProvider.Context) parent.securityContext();
            var mode = admitted.mode();
            assertTrue(mode.allowsTraverseAllLabels());
            try (var child =
                    fixture.api().beginTransaction(org.neo4j.kernel.api.KernelTransaction.Type.EXPLICIT, admitted)) {
                assertSame(
                        admitted.origin(),
                        ((org.dozerdb.security.NativeSecurityProvider.Context) child.securityContext()).origin());
            }
            fixture.policy("REVOKE ROLE publisher FROM worker");
            fixture.policy("GRANT ROLE publisher TO worker");
            assertTrue(mode.allowsTraverseAllLabels(), "Privilege snapshots are never changed in place");
            // The ended authorization no longer hands its mode out.
            assertThrows(org.neo4j.graphdb.security.AuthorizationViolationException.class, admitted::mode);
            // The admitted transaction itself was cancelled by the publication.
            assertTrue(parent.terminationReason().isPresent());
            assertThrows(org.neo4j.graphdb.TransactionTerminatedException.class, parent::securityContext);
            // The context of an admitted transaction cannot admit further work under a later policy.
            assertThrows(org.neo4j.graphdb.security.AuthorizationViolationException.class, () -> fixture.api()
                    .beginTransaction(org.neo4j.kernel.api.KernelTransaction.Type.EXPLICIT, admitted)
                    .close());
            try (var fresh = fixture.api()
                    .beginTransaction(org.neo4j.kernel.api.KernelTransaction.Type.EXPLICIT, fixture.login("worker"))) {
                var readmitted = (org.dozerdb.security.NativeSecurityProvider.Context) fresh.securityContext();
                assertNotEquals(admitted.origin().id(), readmitted.origin().id());
                assertTrue(readmitted.policyRevision() > admitted.policyRevision());
                fresh.createNode();
                fresh.commit();
            }
            assertEquals(1, fixture.nodeCount());
        }
    }

    @Test
    void derivedTransactionBindsTheTargetDatabaseWithoutChangingItsOrigin() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.policy("CREATE DATABASE other");
            fixture.policy("REVOKE ROLE publisher FROM worker");
            fixture.policy("CREATE ROLE cross");
            fixture.policy("GRANT ACCESS ON DATABASE * TO cross");
            fixture.policy("GRANT WRITE ON GRAPH neo4j TO cross");
            fixture.policy("GRANT ROLE cross TO worker");
            var other = (org.neo4j.kernel.internal.GraphDatabaseAPI)
                    fixture.server.databaseManagementService().database("other");
            try (var parent = fixture.api()
                            .beginTransaction(
                                    org.neo4j.kernel.api.KernelTransaction.Type.EXPLICIT, fixture.login("worker"));
                    var child = other.beginTransaction(
                            org.neo4j.kernel.api.KernelTransaction.Type.EXPLICIT, parent.securityContext())) {
                parent.createNode();
                assertThrows(org.neo4j.graphdb.security.AuthorizationViolationException.class, child::createNode);
                var source = (org.dozerdb.security.NativeSecurityProvider.Context) parent.securityContext();
                var target = (org.dozerdb.security.NativeSecurityProvider.Context) child.securityContext();
                assertEquals("other", target.database());
                assertSame(source.origin(), target.origin());
                assertSame(source.lease().origin(), target.lease().origin());
                assertNotEquals(source.lease().databaseId(), target.lease().databaseId());
                assertEquals(
                        parent.kernelTransaction().getDatabaseId(),
                        target.origin().databaseId());
                assertNotEquals(
                        child.kernelTransaction().getDatabaseId(),
                        target.origin().databaseId());
                assertEquals("worker", target.origin().authenticatingUser());
                assertEquals("worker", target.origin().executingUser());
                assertEquals(source.principalId(), target.origin().principalId());
                assertEquals(source.policyRevision(), target.origin().policyRevision());
                assertEquals(source.policyRevision(), target.policyRevision());
            }
        }
    }

    @Test
    void readRestrictionSurvivesMultipleDerivedTransactions() throws Exception {
        try (var fixture = new Fixture();
                var parent = fixture.api()
                        .beginTransaction(
                                org.neo4j.kernel.api.KernelTransaction.Type.EXPLICIT, fixture.login("worker"))) {
            var restricted = parent.securityContext()
                    .withMode(new org.neo4j.kernel.impl.api.security.RestrictedAccessMode(
                            parent.securityContext().mode(),
                            org.neo4j.internal.kernel.api.security.AccessMode.Static.READ));
            try (var child = fixture.api()
                            .beginTransaction(org.neo4j.kernel.api.KernelTransaction.Type.EXPLICIT, restricted);
                    var grandchild = fixture.api()
                            .beginTransaction(
                                    org.neo4j.kernel.api.KernelTransaction.Type.EXPLICIT, child.securityContext())) {
                assertThrows(org.neo4j.graphdb.security.AuthorizationViolationException.class, child::createNode);
                assertThrows(org.neo4j.graphdb.security.AuthorizationViolationException.class, grandchild::createNode);
            }
        }
    }

    @Test
    void workersRetainTheirSnapshotButRejectNewOperationsAfterRevocation() throws Exception {
        try (var fixture = new Fixture()) {
            try (var graph = fixture.admin.session(SessionConfig.forDatabase("neo4j"))) {
                graph.run("CREATE (:Existing {value: 7})").consume();
            }
            var api = (org.neo4j.kernel.internal.GraphDatabaseAPI) fixture.server.defaultDatabaseService();
            var manager =
                    api.getDependencyResolver().resolveDependency(org.neo4j.kernel.api.security.AuthManager.class);
            var login = manager.login(
                    org.neo4j.kernel.api.security.AuthToken.newBasicAuthToken("worker", PASSWORD),
                    org.neo4j.internal.kernel.api.connectioninfo.ClientConnectionInfo.EMBEDDED_CONNECTION);
            try (var tx = api.beginTransaction(org.neo4j.kernel.api.KernelTransaction.Type.EXPLICIT, login)) {
                var kernel = tx.kernelTransaction();
                try (var statement = kernel.acquireStatement();
                        var worker = kernel.createExecutionContext()) {
                    try {
                        var mode = worker.securityContext().mode();
                        assertTrue(mode.allowsTraverseAllLabels());
                        assertTrue(worker.tokenRead().nodeLabel("Existing") >= 0);
                        assertEquals(1, worker.dataRead().countsForNode(-1));
                        try (var cursor = worker.cursors().allocateNodeCursor(worker.cursorContext())) {
                            worker.dataRead().allNodesScan(cursor);
                            assertTrue(cursor.next());
                            fixture.policy("REVOKE ROLE publisher FROM worker");
                            fixture.policy("GRANT ROLE publisher TO worker");
                            assertTrue(mode.allowsTraverseAllLabels(), "Privilege snapshots remain immutable");
                            assertThrows(
                                    org.neo4j.graphdb.security.AuthorizationViolationException.class,
                                    () -> worker.securityContext().mode());
                            // Neo4j 5.26 makes no pre-operation check in its count-store reads; they are refused
                            // because the admitted mode is no longer handed out once the authorization has ended.
                            assertThrows(
                                    org.neo4j.graphdb.security.AuthorizationViolationException.class,
                                    () -> worker.dataRead().countsForNode(-1));
                            assertThrows(
                                    org.neo4j.graphdb.security.AuthorizationViolationException.class,
                                    () -> worker.dataRead().countsForRelationship(-1, -1, -1));
                            try (var later = worker.cursors().allocateNodeCursor(worker.cursorContext())) {
                                assertThrows(RuntimeException.class, () -> worker.dataRead()
                                        .allNodesScan(later));
                            }
                            assertThrows(RuntimeException.class, () -> worker.tokenRead()
                                    .nodeLabel("Existing"));
                            assertThrows(
                                    RuntimeException.class,
                                    () -> worker.schemaRead().indexesGetAll().hasNext());
                        }
                    } finally {
                        worker.complete();
                    }
                }
            }
        }
    }

    @Test
    void countsAndLockingUniqueSeeksAreRefusedOnceTheAuthorizationHasEnded() throws Exception {
        var clock = new org.neo4j.time.FakeClock();
        try (var fixture = new Fixture(clock)) {
            try (var graph = fixture.admin.session(SessionConfig.forDatabase("neo4j"))) {
                graph.run("CREATE CONSTRAINT unique_value FOR (n:Existing) REQUIRE n.value IS UNIQUE")
                        .consume();
                graph.run("CREATE CONSTRAINT unique_weight FOR ()-[r:LINK]-() REQUIRE r.weight IS UNIQUE")
                        .consume();
                graph.run("CREATE (:Existing {value: 7})-[:LINK {weight: 3}]->(:Existing {value: 8})")
                        .consume();
            }
            // The deadline passes without any termination signal (the monitor interval is a day), so the lock
            // client is still usable and only the ended authorization can refuse the seek.
            try (var tx = fixture.api()
                    .beginTransaction(
                            org.neo4j.kernel.api.KernelTransaction.Type.EXPLICIT,
                            fixture.login("worker"),
                            org.neo4j.internal.kernel.api.connectioninfo.ClientConnectionInfo.EMBEDDED_CONNECTION,
                            10,
                            java.util.concurrent.TimeUnit.SECONDS)) {
                var kernel = tx.kernelTransaction();
                try (var statement = kernel.acquireStatement();
                        var nodes = kernel.cursors()
                                .allocateNodeValueIndexCursor(kernel.cursorContext(), kernel.memoryTracker());
                        var relationships = kernel.cursors()
                                .allocateRelationshipValueIndexCursor(kernel.cursorContext(), kernel.memoryTracker())) {
                    var reads = kernel.dataRead();
                    var values = kernel.schemaRead().indexGetForName("unique_value");
                    var weights = kernel.schemaRead().indexGetForName("unique_weight");
                    int value = kernel.tokenRead().propertyKey("value");
                    int weight = kernel.tokenRead().propertyKey("weight");
                    var present = org.neo4j.internal.kernel.api.PropertyIndexQuery.exact(value, 7);
                    var absent = org.neo4j.internal.kernel.api.PropertyIndexQuery.exact(value, 99);
                    var presentWeight = org.neo4j.internal.kernel.api.PropertyIndexQuery.exact(weight, 3);
                    var absentWeight = org.neo4j.internal.kernel.api.PropertyIndexQuery.exact(weight, 99);
                    assertEquals(2, reads.countsForNode(-1));
                    assertEquals(1, reads.countsForRelationship(-1, -1, -1));
                    assertTrue(reads.lockingNodeUniqueIndexSeek(values, nodes, present) >= 0);
                    assertEquals(-1, reads.lockingNodeUniqueIndexSeek(values, nodes, absent));
                    assertTrue(reads.lockingRelationshipUniqueIndexSeek(weights, relationships, presentWeight) >= 0);
                    assertEquals(-1, reads.lockingRelationshipUniqueIndexSeek(weights, relationships, absentWeight));
                    clock.forward(11, java.util.concurrent.TimeUnit.SECONDS);
                    assertFalse(kernel.isTerminated());
                    // Each read is asserted on its own, so none hides behind an earlier refusal; an absent
                    // value is refused too, so the ended authorization learns neither presence nor absence.
                    assertThrows(
                            org.neo4j.graphdb.security.AuthorizationViolationException.class,
                            () -> reads.lockingNodeUniqueIndexSeek(values, nodes, present));
                    assertThrows(
                            org.neo4j.graphdb.security.AuthorizationViolationException.class,
                            () -> reads.lockingNodeUniqueIndexSeek(values, nodes, absent));
                    assertThrows(
                            org.neo4j.graphdb.security.AuthorizationViolationException.class,
                            () -> reads.lockingRelationshipUniqueIndexSeek(weights, relationships, presentWeight));
                    assertThrows(
                            org.neo4j.graphdb.security.AuthorizationViolationException.class,
                            () -> reads.lockingRelationshipUniqueIndexSeek(weights, relationships, absentWeight));
                    assertThrows(
                            org.neo4j.graphdb.security.AuthorizationViolationException.class,
                            () -> reads.countsForNode(-1));
                    assertThrows(
                            org.neo4j.graphdb.security.AuthorizationViolationException.class,
                            () -> reads.countsForRelationship(-1, -1, -1));
                }
            }
            // After a revocation the same reads, obtained before it, are refused as well.
            try (var tx = fixture.api()
                    .beginTransaction(org.neo4j.kernel.api.KernelTransaction.Type.EXPLICIT, fixture.login("worker"))) {
                var reads = tx.kernelTransaction().dataRead();
                assertEquals(2, reads.countsForNode(-1));
                fixture.policy("REVOKE ROLE publisher FROM worker");
                fixture.policy("GRANT ROLE publisher TO worker");
                assertThrows(
                        org.neo4j.graphdb.security.AuthorizationViolationException.class,
                        () -> reads.countsForNode(-1));
                assertThrows(
                        org.neo4j.graphdb.security.AuthorizationViolationException.class,
                        () -> reads.countsForRelationship(-1, -1, -1));
            }
        }
    }

    /**
     * Characterizes the cursors that were already open when the authorization ended. Store cursors ask for the
     * mode on every row, so their next row is refused. Index cursors decide once, when they begin, whether their
     * caller may see every entry, and then ask no more; that known gap is pinned so that a kernel change is
     * noticed. Their remaining rows reach in-process code only: no result record is released and nothing commits
     * after the end.
     */
    @Test
    void openStoreCursorsAreRefusedAndOpenIndexCursorsAreNotOnceTheAuthorizationHasEnded() throws Exception {
        var clock = new org.neo4j.time.FakeClock();
        try (var fixture = new Fixture(clock)) {
            long hubId;
            try (var graph = fixture.admin.session(SessionConfig.forDatabase("neo4j"))) {
                graph.run("CREATE INDEX tagged FOR (n:Tagged) ON (n.tag)").consume();
                graph.run("CALL db.awaitIndexes()").consume();
                hubId = graph.run("CREATE (hub:Tagged {tag: 'a', first: 1, second: 2})-[:LINK]->(:Tagged {tag: 'a'}),"
                                + " (hub)-[:LINK]->(:Leaf) RETURN id(hub) AS hub")
                        .single()
                        .get("hub")
                        .asLong();
            }
            // The deadline passes without any termination signal (the monitor interval is a day), so only the
            // ended authorization can refuse a row.
            try (var tx = fixture.api()
                    .beginTransaction(
                            org.neo4j.kernel.api.KernelTransaction.Type.EXPLICIT,
                            fixture.login("worker"),
                            org.neo4j.internal.kernel.api.connectioninfo.ClientConnectionInfo.EMBEDDED_CONNECTION,
                            10,
                            java.util.concurrent.TimeUnit.SECONDS)) {
                var kernel = tx.kernelTransaction();
                try (var statement = kernel.acquireStatement();
                        var scan = kernel.cursors().allocateNodeCursor(kernel.cursorContext());
                        var links = kernel.cursors().allocateRelationshipScanCursor(kernel.cursorContext());
                        var hub = kernel.cursors().allocateNodeCursor(kernel.cursorContext());
                        var properties = kernel.cursors()
                                .allocatePropertyCursor(kernel.cursorContext(), kernel.memoryTracker());
                        var traversal = kernel.cursors().allocateRelationshipTraversalCursor(kernel.cursorContext());
                        var labelled = kernel.cursors().allocateNodeLabelIndexCursor(kernel.cursorContext());
                        var sought = kernel.cursors()
                                .allocateNodeValueIndexCursor(kernel.cursorContext(), kernel.memoryTracker());
                        var late = kernel.cursors()
                                .allocateNodeValueIndexCursor(kernel.cursorContext(), kernel.memoryTracker())) {
                    var reads = kernel.dataRead();
                    // Each cursor is opened while the authorization lasts and has a row still to come.
                    reads.allNodesScan(scan);
                    assertTrue(scan.next());
                    reads.allRelationshipsScan(links);
                    assertTrue(links.next());
                    reads.singleNode(hubId, hub);
                    assertTrue(hub.next());
                    hub.properties(properties);
                    assertTrue(properties.next());
                    hub.relationships(traversal, org.neo4j.storageengine.api.RelationshipSelection.ALL_RELATIONSHIPS);
                    assertTrue(traversal.next());
                    reads.nodeLabelScan(
                            reads.tokenReadSession(kernel.schemaRead()
                                    .index(org.neo4j.internal.schema.SchemaDescriptors.ANY_TOKEN_NODE_SCHEMA_DESCRIPTOR)
                                    .next()),
                            labelled,
                            org.neo4j.internal.kernel.api.IndexQueryConstraints.unconstrained(),
                            new org.neo4j.internal.kernel.api.TokenPredicate(
                                    kernel.tokenRead().nodeLabel("Tagged")),
                            kernel.cursorContext());
                    assertTrue(labelled.next());
                    var tagged = reads.indexReadSession(kernel.schemaRead().indexGetForName("tagged"));
                    var tagA = org.neo4j.internal.kernel.api.PropertyIndexQuery.exact(
                            kernel.tokenRead().propertyKey("tag"), "a");
                    reads.nodeIndexSeek(
                            kernel.queryContext(),
                            tagged,
                            sought,
                            org.neo4j.internal.kernel.api.IndexQueryConstraints.unconstrained(),
                            tagA);
                    assertTrue(sought.next());
                    clock.forward(11, java.util.concurrent.TimeUnit.SECONDS);
                    assertFalse(kernel.isTerminated());
                    // Store cursors: the next row is refused.
                    assertThrows(org.neo4j.graphdb.security.AuthorizationViolationException.class, scan::next);
                    assertThrows(org.neo4j.graphdb.security.AuthorizationViolationException.class, links::next);
                    assertThrows(org.neo4j.graphdb.security.AuthorizationViolationException.class, properties::next);
                    assertThrows(org.neo4j.graphdb.security.AuthorizationViolationException.class, traversal::next);
                    // Index cursors already open: the next row is not refused (the known gap).
                    assertTrue(labelled.next());
                    assertTrue(sought.next());
                    // An index seek begun after the end is refused.
                    assertThrows(
                            org.neo4j.graphdb.security.AuthorizationViolationException.class,
                            () -> reads.nodeIndexSeek(
                                    kernel.queryContext(),
                                    tagged,
                                    late,
                                    org.neo4j.internal.kernel.api.IndexQueryConstraints.unconstrained(),
                                    tagA));
                }
            }
        }
    }

    @Test
    void retiredWorkerAndDelayedCancellationCannotBorrowAnotherTransactionsIdentity() throws Exception {
        try (var fixture = new Fixture()) {
            var api = fixture.api();
            org.neo4j.kernel.api.KernelTransaction oldKernel;
            org.neo4j.internal.kernel.api.TokenRead oldTokens;
            long oldSequence;
            Runnable delayedCancellation;
            try (var tx = api.beginTransaction(
                    org.neo4j.kernel.api.KernelTransaction.Type.EXPLICIT, fixture.login("worker"))) {
                oldKernel = tx.kernelTransaction();
                oldSequence = oldKernel.getTransactionSequenceNumber();
                var context = (org.dozerdb.security.NativeSecurityProvider.Context) oldKernel.securityContext();
                delayedCancellation = context.lease().cancellation();
                try (var statement = oldKernel.acquireStatement();
                        var worker = oldKernel.createExecutionContext()) {
                    oldTokens = worker.tokenRead();
                    assertEquals(-1, oldTokens.nodeLabel("NeverCreated"));
                    worker.complete();
                }
            }
            var held = new java.util.ArrayList<org.neo4j.kernel.impl.coreapi.InternalTransaction>();
            try {
                org.neo4j.kernel.impl.coreapi.InternalTransaction reused = null;
                for (int attempt = 0; attempt < 32; attempt++) {
                    var candidate = api.beginTransaction(
                            org.neo4j.kernel.api.KernelTransaction.Type.EXPLICIT, fixture.login("neo4j"));
                    held.add(candidate);
                    if (candidate.kernelTransaction() == oldKernel) {
                        reused = candidate;
                        break;
                    }
                }
                assertNotNull(reused, "The test must exercise actual kernel object reuse");
                assertNotEquals(oldSequence, reused.kernelTransaction().getTransactionSequenceNumber());
                assertEquals("neo4j", reused.securityContext().subject().executingUser());
                delayedCancellation.run();
                reused.kernelTransaction().assertOpen();
                assertThrows(RuntimeException.class, () -> oldTokens.nodeLabel("NeverCreated"));
                reused.createNode();
                reused.commit();
            } finally {
                for (var tx : held) tx.close();
            }
            assertEquals(1, fixture.nodeCount());
        }
    }

    @Test
    void staleAdmissionFailureCleansUpAndDoesNotPreventFreshTransactions() throws Exception {
        var barrier = new Barrier(1);
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try (var fixture = new Fixture()) {
            var authenticated = fixture.login("worker");
            var delayed =
                    new org.neo4j.internal.kernel.api.security.LoginContext(
                            authenticated.subject(), authenticated.connectionInfo()) {
                        @Override
                        public org.neo4j.internal.kernel.api.security.SecurityContext authorize(
                                IdLookup lookup,
                                org.neo4j.kernel.database.PrivilegeDatabaseReference database,
                                org.neo4j.internal.kernel.api.security.AbstractSecurityLog log) {
                            var authorized = authenticated.authorize(lookup, database, log);
                            barrier.entered.countDown();
                            try {
                                if (!barrier.release.await(
                                        2 * WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS))
                                    throw new IllegalStateException("Admission barrier timed out");
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException(interrupted);
                            }
                            return authorized;
                        }
                    };
            var admission = executor.submit(() -> {
                try (var tx =
                        fixture.api().beginTransaction(org.neo4j.kernel.api.KernelTransaction.Type.EXPLICIT, delayed)) {
                    tx.createNode();
                    tx.commit();
                }
            });
            try {
                assertTrue(barrier.entered.await(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS));
                fixture.policy("REVOKE ROLE publisher FROM worker");
                fixture.policy("GRANT ROLE publisher TO worker");
                barrier.release.countDown();
                var failure = assertThrows(
                        java.util.concurrent.ExecutionException.class,
                        () -> admission.get(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS));
                assertInstanceOf(org.neo4j.graphdb.security.AuthorizationViolationException.class, failure.getCause());
                assertEquals(0, fixture.nodeCount());
                try (var fresh = fixture.worker.session(SessionConfig.forDatabase("neo4j"))) {
                    fresh.run("CREATE (:AfterFailedAdmission)").consume();
                }
                assertEquals(1, fixture.nodeCount());
            } finally {
                barrier.release.countDown();
                if (!admission.isDone()) admission.cancel(true);
            }
        } finally {
            barrier.release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    @Test
    void completedWorkerRejectsOperationsEvenWhileItsParentRemainsOpen() throws Exception {
        try (var fixture = new Fixture();
                var tx = fixture.api()
                        .beginTransaction(
                                org.neo4j.kernel.api.KernelTransaction.Type.EXPLICIT, fixture.login("worker"))) {
            var parent = tx.kernelTransaction();
            try (var statement = parent.acquireStatement();
                    var worker = parent.createExecutionContext()) {
                var tokens = worker.tokenRead();
                var reads = worker.dataRead();
                var schema = worker.schemaRead();
                var procedures = worker.procedures();
                assertEquals(-1, tokens.nodeLabel("BeforeComplete"));
                assertFalse(reads.nodeExists(0));
                worker.complete();
                assertThrows(RuntimeException.class, () -> tokens.nodeLabel("AfterComplete"));
                assertThrows(RuntimeException.class, () -> reads.nodeExists(0));
                // Characterization of the pinned kernel, not a DozerDB guarantee: at 5.26.35 the count-store
                // reads make no pre-operation check at all, for a worker or for the transaction itself, where
                // the calendar kernel checks. Pinned so that an upstream change is noticed.
                assertEquals(0, reads.countsForNode(-1));
                assertThrows(
                        RuntimeException.class, () -> schema.indexesGetAll().hasNext());
                // Calendar completes a second time here; the 5.26 worker's completion is not repeatable.
            }
            parent.assertOpen();
            tx.createNode();
            tx.commit();
        }
    }

    @Test
    void previouslyInvalidatedOriginStillReceivesLaterIndependentCancellation() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.policy("CREATE USER mutator SET PASSWORD 'derived-password-123' CHANGE NOT REQUIRED");
            fixture.policy("GRANT ROLE admin TO mutator");
            var system = (org.neo4j.kernel.internal.GraphDatabaseAPI)
                    fixture.server.databaseManagementService().database("system");
            try (var parent = system.beginTransaction(
                    org.neo4j.kernel.api.KernelTransaction.Type.EXPLICIT, fixture.login("mutator"))) {
                try (var child = system.beginTransaction(
                        org.neo4j.kernel.api.KernelTransaction.Type.EXPLICIT, parent.securityContext())) {
                    child.execute("REVOKE ROLE admin FROM mutator").close();
                    child.commit();
                }
                var kernel = parent.kernelTransaction();
                assertFalse(kernel.isTerminated(), "Only eager cancellation was skipped for this mutating lineage");
                assertThrows(org.neo4j.graphdb.security.AuthorizationViolationException.class, kernel::assertOpen);
                fixture.policy("CREATE ROLE unrelatedChange");
                assertTrue(kernel.isTerminated(), "Prior synchronous invalidation must not suppress later signalling");
            }
        }
    }

    @Test
    void policyMutationDoesNotExemptItsOriginFromFurtherProtectedWork() {
        try (var fixture = new Fixture()) {
            fixture.policy("CREATE USER mutator SET PASSWORD 'derived-password-123' CHANGE NOT REQUIRED");
            fixture.policy("GRANT ROLE admin TO mutator");
            try (var driver = GraphDatabase.driver(fixture.server.boltURI(), AuthTokens.basic("mutator", PASSWORD));
                    var session = driver.session(SessionConfig.forDatabase("system"))) {
                assertThrows(
                        org.neo4j.driver.exceptions.ClientException.class,
                        () -> session.run("CALL derived.mutateOwnPolicy()").consume());
            }
            var roles = fixture.system
                    .run("SHOW USERS YIELD user, roles WHERE user = 'mutator' RETURN roles")
                    .single()
                    .get("roles")
                    .asList();
            assertFalse(roles.contains("admin"), "The inner policy change committed before protected work failed");
        }
    }

    @Test
    void replacementAndWorkerCannotExtendTheOriginatingDeadline() throws Exception {
        var clock = new org.neo4j.time.FakeClock();
        try (var fixture = new Fixture(clock);
                var transaction = fixture.api()
                        .beginTransaction(
                                org.neo4j.kernel.api.KernelTransaction.Type.EXPLICIT,
                                fixture.login("worker"),
                                org.neo4j.internal.kernel.api.connectioninfo.ClientConnectionInfo.EMBEDDED_CONNECTION,
                                10,
                                java.util.concurrent.TimeUnit.SECONDS)) {
            var factory = org.neo4j.kernel.impl.query.Neo4jTransactionalContextFactory.create(
                    new org.neo4j.cypher.internal.javacompat.GraphDatabaseCypherService(fixture.api()));
            var context = factory.newContext(
                    transaction,
                    "RETURN 1",
                    org.neo4j.values.virtual.VirtualValues.EMPTY_MAP,
                    org.neo4j.kernel.impl.query.QueryExecutionConfiguration.DEFAULT_CONFIG);
            try {
                var original = transaction.kernelTransaction();
                var origin =
                        ((org.dozerdb.security.NativeSecurityProvider.Context) original.securityContext()).origin();
                assertEquals(
                        java.util.concurrent.TimeUnit.SECONDS.toNanos(10),
                        original.timeout().timeoutNanos());
                clock.forward(6, java.util.concurrent.TimeUnit.SECONDS);
                context.commitAndRestartTx();
                assertNotSame(original, transaction.kernelTransaction());
                var replacement = transaction.kernelTransaction();
                assertSame(
                        origin,
                        ((org.dozerdb.security.NativeSecurityProvider.Context) replacement.securityContext()).origin());
                // The replacement asked for the default timeout; it gets what is left of its origin's.
                assertEquals(
                        java.util.concurrent.TimeUnit.SECONDS.toNanos(4),
                        replacement.timeout().timeoutNanos());
                try (var longer = fixture.api()
                        .beginTransaction(
                                org.neo4j.kernel.api.KernelTransaction.Type.EXPLICIT,
                                replacement.securityContext(),
                                org.neo4j.internal.kernel.api.connectioninfo.ClientConnectionInfo.EMBEDDED_CONNECTION,
                                60,
                                java.util.concurrent.TimeUnit.SECONDS)) {
                    assertEquals(
                            java.util.concurrent.TimeUnit.SECONDS.toNanos(4),
                            longer.kernelTransaction().timeout().timeoutNanos());
                }
                try (var shorter = fixture.api()
                        .beginTransaction(
                                org.neo4j.kernel.api.KernelTransaction.Type.EXPLICIT,
                                replacement.securityContext(),
                                org.neo4j.internal.kernel.api.connectioninfo.ClientConnectionInfo.EMBEDDED_CONNECTION,
                                1,
                                java.util.concurrent.TimeUnit.SECONDS)) {
                    assertEquals(
                            java.util.concurrent.TimeUnit.SECONDS.toNanos(1),
                            shorter.kernelTransaction().timeout().timeoutNanos());
                }
                try (var worker = replacement.createExecutionContext()) {
                    try {
                        assertEquals(-1, worker.tokenRead().nodeLabel("BeforeExpiry"));
                        clock.forward(5, java.util.concurrent.TimeUnit.SECONDS);
                        // The bound is checked at every operation, not only when the monitor next looks.
                        assertThrows(
                                org.neo4j.graphdb.security.AuthorizationViolationException.class,
                                () -> worker.tokenRead().nodeLabel("AfterExpiry"));
                        assertThrows(
                                org.neo4j.graphdb.security.AuthorizationViolationException.class,
                                replacement::assertOpen);
                        assertThrows(
                                org.neo4j.graphdb.security.AuthorizationViolationException.class, () -> fixture.api()
                                        .beginTransaction(
                                                org.neo4j.kernel.api.KernelTransaction.Type.EXPLICIT,
                                                replacement.securityContext()));
                    } finally {
                        worker.complete();
                    }
                }
            } finally {
                context.close();
            }
        }
    }

    @Test
    void serialSubqueriesStopProtectedWorkAfterRevocation() throws Exception {
        subqueriesRejectRevokedAuthority("IN TRANSACTIONS OF 1 ROW", 1);
    }

    @Test
    void concurrentSubqueriesStopProtectedWorkAfterRevocation() throws Exception {
        subqueriesRejectRevokedAuthority("IN 2 CONCURRENT TRANSACTIONS OF 1 ROW", 2);
    }

    private void subqueriesRejectRevokedAuthority(String batching, int parties) throws Exception {
        String key = java.util.UUID.randomUUID().toString();
        var barrier = new Barrier(parties);
        BARRIERS.put(key, barrier);
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try (var fixture = new Fixture()) {
            var query = executor.submit(() -> {
                try (var session = fixture.worker.session(SessionConfig.forDatabase("neo4j"))) {
                    session.run(
                                    "UNWIND range(1,4) AS i CALL (i) { CALL derived.pause($key) "
                                            + "CREATE (:DerivedBatch {value:i}) } " + batching + " RETURN count(*)",
                                    java.util.Map.of("key", key))
                            .consume();
                }
            });
            try {
                assertTrue(
                        barrier.entered.await(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS),
                        "Actual inner transactions must reach the fixture before revocation");
                fixture.policy("REVOKE ROLE publisher FROM worker");
                fixture.policy("GRANT ROLE publisher TO worker");
                barrier.release.countDown();
                var failed = assertThrows(
                        java.util.concurrent.ExecutionException.class,
                        () -> query.get(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS));
                assertInstanceOf(org.neo4j.driver.exceptions.Neo4jException.class, failed.getCause());
                assertEquals(0, fixture.nodeCount());
                try (var fresh = fixture.worker.session(SessionConfig.forDatabase("neo4j"))) {
                    fresh.run("CREATE (:FreshAfterFailure)").consume();
                }
                assertEquals(1, fixture.nodeCount());
            } finally {
                barrier.release.countDown();
                if (!query.isDone()) query.cancel(true);
            }
        } finally {
            barrier.release.countDown();
            BARRIERS.remove(key);
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    private static final class Barrier {
        final java.util.concurrent.CountDownLatch entered;
        final java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);

        Barrier(int parties) {
            entered = new java.util.concurrent.CountDownLatch(parties);
        }
    }

    @Test
    void parallelRuntimeRequestReportsTheActualSlottedFallback() {
        try (var fixture = new Fixture();
                var session = fixture.worker.session(SessionConfig.forDatabase("neo4j"))) {
            var summary = session.run("CYPHER runtime=parallel PROFILE UNWIND range(1,4) AS i RETURN i")
                    .consume();
            assertEquals("SLOTTED", summary.profile().arguments().get("runtime").asString());
            assertTrue(summary.notifications().stream().anyMatch(notification -> notification
                    .description()
                    .toLowerCase(java.util.Locale.ROOT)
                    .contains("runtime")));
        }
    }

    @Test
    void workerProcedureExceptionRestoresAuthorityAndReleasesItsScope() throws Exception {
        try (var fixture = new Fixture();
                var tx = fixture.api()
                        .beginTransaction(
                                org.neo4j.kernel.api.KernelTransaction.Type.EXPLICIT, fixture.login("worker"))) {
            var parent = tx.kernelTransaction();
            try (var statement = parent.acquireStatement();
                    var worker = parent.createExecutionContext()) {
                try {
                    var procedures = worker.procedures();
                    int id = procedures
                            .procedureGet(
                                    new org.neo4j.internal.kernel.api.procs.QualifiedName("derived", "fail"),
                                    org.neo4j.kernel.api.QueryLanguage.CYPHER_5)
                            .id();
                    var mode = worker.securityContext().mode();
                    assertThrows(
                            org.neo4j.internal.kernel.api.exceptions.ProcedureException.class,
                            () -> procedures.procedureCallRead(
                                    id,
                                    new org.neo4j.values.AnyValue[0],
                                    org.neo4j.internal.kernel.api.procs.ProcedureCallContext.EMPTY));
                    assertSame(mode, worker.securityContext().mode());
                    assertEquals(0, worker.dataRead().countsForNode(-1));
                } finally {
                    worker.complete();
                }
            }
            parent.assertOpen();
            tx.createNode();
            tx.commit();
        }
    }

    public static class Capture {
        @Context
        public GraphDatabaseService database;

        @Context
        public org.neo4j.graphdb.Transaction transaction;

        @Procedure(name = "derived.fail", mode = org.neo4j.procedure.Mode.READ)
        public void fail() {
            throw new IllegalStateException("Expected derived fixture failure");
        }

        @Procedure(name = "derived.pause", mode = org.neo4j.procedure.Mode.READ)
        public void pause(@Name("key") String key) throws InterruptedException {
            var barrier = BARRIERS.get(key);
            if (barrier != null) {
                barrier.entered.countDown();
                if (!barrier.release.await(2 * WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS))
                    throw new IllegalStateException("Derived-context barrier timed out");
            }
        }

        @org.neo4j.kernel.api.procedure.SystemProcedure
        @Procedure(name = "derived.mutateOwnPolicy", mode = org.neo4j.procedure.Mode.WRITE)
        public void mutateOwnPolicy() {
            database.executeTransactionally("REVOKE ROLE admin FROM mutator");
            ((org.neo4j.kernel.impl.coreapi.InternalTransaction) transaction)
                    .kernelTransaction()
                    .tokenRead()
                    .nodeLabel("ProtectedAfterPolicyMutation");
        }

        @Procedure(name = "derived.capture", mode = org.neo4j.procedure.Mode.WRITE)
        public void capture(@Name("key") String key) {
            CAPTURED.put(key, database);
        }
    }

    private static final class Fixture implements AutoCloseable {
        final org.neo4j.harness.Neo4j server;
        final org.neo4j.driver.Driver admin;
        final org.neo4j.driver.Driver worker;
        final org.neo4j.driver.Session system;

        Fixture() {
            this(null);
        }

        Fixture(org.neo4j.time.FakeClock clock) {
            var builder = clock == null
                    ? DozerDbBuilders.newInProcessBuilder()
                    : new org.neo4j.harness.internal.DozerDbInProcessNeo4jBuilder() {
                        @Override
                        protected org.neo4j.dbms.api.DatabaseManagementService createNeo(
                                org.neo4j.configuration.Config config,
                                org.neo4j.graphdb.facade.ExternalDependencies dependencies) {
                            // A trusted test seam: the server's own clock, so the bound is deterministic.
                            var supplied = dependencies.dependencies() == null
                                    ? new org.neo4j.collection.Dependencies()
                                    : new org.neo4j.collection.Dependencies(dependencies.dependencies());
                            supplied.satisfyDependency(clock);
                            var configured = org.neo4j.graphdb.facade.GraphDatabaseDependencies.newDependencies(
                                            dependencies)
                                    .dependencies(supplied);
                            return new org.dozerdb.security.DozerDbManagementServiceFactory()
                                    .build(config, false, configured);
                        }
                    };
            server = builder.withConfig(
                            GraphDatabaseSettings.transaction_monitor_check_interval, java.time.Duration.ofDays(1))
                    .withDisabledServer()
                    .withConfig(GraphDatabaseSettings.auth_enabled, true)
                    .withConfig(GraphDatabaseSettings.procedure_unrestricted, java.util.List.of("derived.*"))
                    .withProcedure(Capture.class)
                    .build();
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var initial = bootstrap.session(SessionConfig.forDatabase("system"))) {
                initial.run(
                                "ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO $password",
                                java.util.Map.of("password", PASSWORD))
                        .consume();
            }
            admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", PASSWORD));
            system = admin.session(SessionConfig.forDatabase("system"));
            policy("CREATE USER worker SET PASSWORD 'derived-password-123' CHANGE NOT REQUIRED");
            policy("GRANT ROLE publisher TO worker");
            worker = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("worker", PASSWORD));
        }

        org.neo4j.kernel.internal.GraphDatabaseAPI api() {
            return (org.neo4j.kernel.internal.GraphDatabaseAPI) server.defaultDatabaseService();
        }

        org.neo4j.internal.kernel.api.security.LoginContext login(String user) throws Exception {
            return api().getDependencyResolver()
                    .resolveDependency(org.neo4j.kernel.api.security.AuthManager.class)
                    .login(
                            org.neo4j.kernel.api.security.AuthToken.newBasicAuthToken(user, PASSWORD),
                            org.neo4j.internal.kernel.api.connectioninfo.ClientConnectionInfo.EMBEDDED_CONNECTION);
        }

        void policy(String query) {
            system.run(query).consume();
        }

        long nodeCount() {
            try (var graph = admin.session(SessionConfig.forDatabase("neo4j"))) {
                return graph.run("MATCH (n) RETURN count(n) AS count")
                        .single()
                        .get("count")
                        .asLong();
            }
        }

        @Override
        public void close() {
            worker.close();
            system.close();
            admin.close();
            server.close();
        }
    }
}
