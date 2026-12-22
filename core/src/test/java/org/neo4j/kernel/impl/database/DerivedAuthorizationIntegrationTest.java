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
                            // The ended authorization no longer hands its mode out, and the count reads are
                            // refused. (The open cursor took the mode when its scan began; whether its next row
                            // is refused depends on JVM assertions, so it is not asserted here.)
                            assertThrows(
                                    org.neo4j.graphdb.security.AuthorizationViolationException.class,
                                    () -> worker.securityContext().mode());
                            // The publication also cancelled the transaction, which the kernel reports first.
                            assertThrows(
                                    RuntimeException.class,
                                    () -> worker.dataRead().countsForNode(-1));
                            assertThrows(
                                    RuntimeException.class,
                                    () -> worker.dataRead().countsForRelationship(-1, -1, -1));
                            assertThrows(
                                    RuntimeException.class,
                                    () -> worker.tokenRead().nodeLabel("Existing"));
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
                var admitted = kernel.securityContext();
                try (var statement = kernel.acquireStatement();
                        var scan = kernel.cursors().allocateNodeCursor(kernel.cursorContext());
                        var nodes = kernel.cursors()
                                .allocateNodeValueIndexCursor(kernel.cursorContext(), kernel.memoryTracker());
                        var relationships = kernel.cursors()
                                .allocateRelationshipValueIndexCursor(kernel.cursorContext(), kernel.memoryTracker())) {
                    var reads = kernel.dataRead();
                    var values = reads.indexReadSession(kernel.schemaRead().indexGetForName("unique_value"));
                    var weights = reads.indexReadSession(kernel.schemaRead().indexGetForName("unique_weight"));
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
                    assertNotNull(admitted.mode());
                    reads.allNodesScan(scan);
                    assertTrue(scan.next());
                    clock.forward(11, java.util.concurrent.TimeUnit.SECONDS);
                    assertFalse(kernel.isTerminated());
                    // The ended authorization no longer hands its mode out, and a new scan with the cursor that
                    // was open before the end is refused. (That cursor took the mode when its scan began; whether
                    // its next row is refused depends on JVM assertions, so it is not asserted here.)
                    assertThrows(org.neo4j.graphdb.security.AuthorizationViolationException.class, admitted::mode);
                    assertThrows(
                            org.neo4j.graphdb.security.AuthorizationViolationException.class,
                            () -> reads.allNodesScan(scan));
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
            // After a revocation inside an open transaction the context admitted before it is refused as well.
            try (var tx = fixture.api()
                    .beginTransaction(org.neo4j.kernel.api.KernelTransaction.Type.EXPLICIT, fixture.login("worker"))) {
                var admitted = tx.kernelTransaction().securityContext();
                var reads = tx.kernelTransaction().dataRead();
                assertEquals(2, reads.countsForNode(-1));
                assertNotNull(admitted.mode());
                fixture.policy("REVOKE ROLE publisher FROM worker");
                fixture.policy("GRANT ROLE publisher TO worker");
                assertThrows(org.neo4j.graphdb.security.AuthorizationViolationException.class, admitted::mode);
                assertThrows(RuntimeException.class, () -> reads.countsForNode(-1));
                assertThrows(RuntimeException.class, () -> reads.countsForRelationship(-1, -1, -1));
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
                assertSame(source.lease().origin(), target.lease().origin());
                assertNotEquals(source.lease().databaseId(), target.lease().databaseId());
                assertEquals(
                        child.kernelTransaction().getDatabaseId(),
                        target.lease().databaseId());
                assertEquals("worker", target.lease().origin().authenticatingUser());
                assertEquals("worker", target.lease().origin().executingUser());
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
                            org.neo4j.internal.kernel.api.security.StaticAccessMode.READ));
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
            try (var context = factory.newContext(
                    transaction,
                    "RETURN 1",
                    org.neo4j.values.virtual.VirtualValues.EMPTY_MAP,
                    org.neo4j.kernel.impl.query.QueryExecutionConfiguration.DEFAULT_CONFIG)) {
                var original = transaction.kernelTransaction();
                clock.forward(6, java.util.concurrent.TimeUnit.SECONDS);
                context.commitAndRestartTx();
                assertNotSame(original, transaction.kernelTransaction());
                var replacement = transaction.kernelTransaction();
                try (var worker = replacement.createExecutionContext()) {
                    try {
                        assertEquals(-1, worker.tokenRead().nodeLabel("BeforeExpiry"));
                        clock.forward(5, java.util.concurrent.TimeUnit.SECONDS);
                        assertThrows(
                                org.neo4j.graphdb.security.AuthorizationViolationException.class,
                                () -> worker.tokenRead().nodeLabel("AfterExpiry"));
                        assertThrows(
                                org.neo4j.graphdb.security.AuthorizationViolationException.class,
                                replacement::assertOpen);
                        assertThrows(
                                org.neo4j.graphdb.security.AuthorizationViolationException.class,
                                () -> fixture.api()
                                        .beginTransaction(
                                                org.neo4j.kernel.api.KernelTransaction.Type.EXPLICIT,
                                                replacement.securityContext()));
                    } finally {
                        worker.complete();
                    }
                }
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
                                org.neo4j.internal.kernel.api.security.AbstractSecurityLog log,
                                long evaluationTime) {
                            var authorized = authenticated.authorize(lookup, database, log, evaluationTime);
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
    void parallelRuntimeRequestReportsTheActualSlottedFallback() {
        try (var fixture = new Fixture();
                var session = fixture.worker.session(SessionConfig.forDatabase("neo4j"))) {
            var summary = session.run("CYPHER runtime=parallel PROFILE UNWIND range(1,4) AS i RETURN i")
                    .consume();
            assertEquals("SLOTTED", summary.profile().arguments().get("runtime").asString());
            assertTrue(summary.notifications().stream()
                    .anyMatch(notification -> notification
                            .description()
                            .toLowerCase(java.util.Locale.ROOT)
                            .contains("runtime")));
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
                worker.complete();
                assertThrows(RuntimeException.class, () -> tokens.nodeLabel("AfterComplete"));
                assertThrows(RuntimeException.class, () -> reads.countsForNode(-1));
                assertThrows(
                        RuntimeException.class, () -> schema.indexesGetAll().hasNext());
                worker.complete();
            }
            parent.assertOpen();
            tx.createNode();
            tx.commit();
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
                                    org.neo4j.kernel.api.QueryLanguage.CYPHER_25)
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
