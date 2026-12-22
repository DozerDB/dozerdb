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

import org.dozerdb.test.WaitLimit;
import org.junit.jupiter.api.Test;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.kernel.api.KernelTransaction;
import org.neo4j.kernel.internal.GraphDatabaseAPI;

class AuthorizationOrderingIntegrationTest {
    private static final String PASSWORD = "ordering-password-123";

    @Test
    void nativeConstraintRefusalsRetainClientDiagnosticBeforeStorageCommit() {
        try (var fixture = new Fixture();
                var graph = fixture.admin.session(SessionConfig.forDatabase("neo4j"))) {
            graph.run("CREATE CONSTRAINT required_email FOR (n:RequiredEmail) REQUIRE n.email IS NOT NULL")
                    .consume();
            graph.run("CREATE CONSTRAINT unique_email FOR (n:RequiredEmail) REQUIRE n.email IS UNIQUE")
                    .consume();
            graph.run("CREATE CONSTRAINT account_key FOR (n:KeyAccount) REQUIRE (n.tenant,n.ext) IS NODE KEY")
                    .consume();
            graph.run("CREATE CONSTRAINT integer_age FOR (n:RequiredEmail) REQUIRE n.age IS :: INTEGER")
                    .consume();
            graph.run("CREATE (:RequiredEmail {email:'a@x',age:30}), (:KeyAccount {tenant:'t1',ext:'e1'})")
                    .consume();
            var checks = new java.util.ArrayList<org.junit.jupiter.api.function.Executable>();
            for (var request : java.util.List.of(
                    java.util.List.of("CREATE (:RequiredEmail {age:1})", "must have the property `email`", "22N77"),
                    java.util.List.of(
                            "CREATE (:RequiredEmail {email:'a@x',age:2})",
                            "already exists with label `RequiredEmail` and property `email`",
                            "22N79"),
                    java.util.List.of(
                            "CREATE (:KeyAccount {tenant:'t1'})",
                            "must have the properties (`tenant`, `ext`)",
                            "22N77"),
                    java.util.List.of(
                            "MATCH (n:RequiredEmail) SET n.age='old'",
                            "required the property `age` to be of type `INTEGER`",
                            "22N78"))) {
                for (boolean explicit : new boolean[] {false, true})
                    checks.add(() -> {
                        var failure = assertThrows(org.neo4j.driver.exceptions.ClientException.class, () -> {
                            if (explicit) {
                                try (var transaction = graph.beginTransaction()) {
                                    transaction.run(request.get(0)).consume();
                                    transaction.commit();
                                }
                            } else graph.run(request.get(0)).consume();
                        });
                        assertEquals("Neo.ClientError.Schema.ConstraintValidationFailed", failure.code());
                        assertTrue(failure.getMessage().contains(request.get(1)), failure.getMessage());
                        // Neo4j 5.26 wraps a commit-time constraint refusal without its GQL status object, so the
                        // client never saw the specific status on this line; none is claimed here either.
                        assertFalse(failure.containsGqlStatus(request.get(2)), failure.statusDescription());
                        assertFalse(failure.getMessage().contains("CANCELLED_BEFORE_EFFECT"), failure.getMessage());
                    });
            }
            assertAll(checks);
            assertEquals(2, fixture.nodeCount());
            assertEquals(
                    30,
                    graph.run("MATCH (n:RequiredEmail) RETURN n.age AS age")
                            .single()
                            .get("age")
                            .asInt());
        }
    }

    @Test
    void aConstraintRefusalIsNeo4jsOwnWhenTheTransactionAlsoCreatedNames() throws Exception {
        try (var fixture = new Fixture();
                var graph = fixture.admin.session(SessionConfig.forDatabase("neo4j"))) {
            graph.run("CREATE CONSTRAINT required_email FOR (n:RequiredEmail) REQUIRE n.email IS NOT NULL")
                    .consume();
            for (var statement : java.util.List.of(
                    "CREATE (:RequiredEmail:NewLabel)",
                    "CREATE (:RequiredEmail {newKey: 1})",
                    "CREATE (:RequiredEmail)-[:NEW_TYPE]->()")) {
                var failure = assertThrows(
                        org.neo4j.driver.exceptions.ClientException.class,
                        () -> graph.run(statement).consume(),
                        statement);
                assertEquals("Neo.ClientError.Schema.ConstraintValidationFailed", failure.code(), statement);
                assertTrue(
                        failure.getMessage()
                                .matches("Node\\(\\d+\\) with label `RequiredEmail` must have the property `email`"),
                        failure.getMessage());
            }
            assertEquals(0, fixture.nodeCount());
            try (var transaction =
                    fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, fixture.login())) {
                var names = transaction.kernelTransaction().tokenRead();
                assertTrue(names.nodeLabel("NewLabel") >= 0, "a new name is kept, as in Neo4j");
                assertTrue(names.propertyKey("newKey") >= 0);
                assertTrue(names.relationshipType("NEW_TYPE") >= 0);
            }
        }
    }

    @Test
    void aNodeThatStillHasRelationshipsIsRefusedWithNeo4jsMessage() throws Exception {
        try (var fixture = new Fixture();
                var graph = fixture.admin.session(SessionConfig.forDatabase("neo4j"))) {
            graph.run("CREATE (:Hub)-[:TO]->(:Leaf)").consume();
            for (var statement :
                    java.util.List.of("MATCH (n:Hub) DELETE n", "MATCH (n:Hub) CREATE (:NewLabel) DELETE n")) {
                var failure = assertThrows(
                        org.neo4j.driver.exceptions.ClientException.class,
                        () -> graph.run(statement).consume(),
                        statement);
                assertEquals("Neo.ClientError.Schema.ConstraintValidationFailed", failure.code(), statement);
                assertTrue(
                        failure.getMessage()
                                .matches("Cannot delete node<\\d+>, because it still has relationships\\. "
                                        + "To delete this node, you must first delete its relationships\\."),
                        failure.getMessage());
            }
            var created = assertThrows(
                    org.neo4j.driver.exceptions.ClientException.class,
                    () -> graph.run("CREATE (a)-[:TO]->() DELETE a").consume());
            assertEquals("Neo.ClientError.Schema.ConstraintValidationFailed", created.code());
            assertTrue(created.getMessage().contains("because it still has relationships"), created.getMessage());
            assertEquals(2, fixture.nodeCount());
        }
    }

    @Test
    void aBatchThatAConstraintRefusesDoesNotEndTheOtherBatches() throws Exception {
        try (var fixture = new Fixture();
                var graph = fixture.admin.session(SessionConfig.forDatabase("neo4j"))) {
            graph.run("CREATE CONSTRAINT required_email FOR (n:RequiredEmail) REQUIRE n.email IS NOT NULL")
                    .consume();
            String load = "UNWIND [1, 2, 3, 4] AS i CALL (i) { CREATE (n:RequiredEmail {row: i}) "
                    + "SET n.email = CASE WHEN i <> 3 THEN 'a@x' END } IN %sTRANSACTIONS OF 1 ROW ON ERROR %s "
                    + "REPORT STATUS AS s WITH i, s ORDER BY i RETURN i, s.committed AS committed, s.errorMessage AS error";
            int stored = 0;
            for (var mode : java.util.List.of(
                    java.util.List.of("", "CONTINUE", "true true false true"),
                    java.util.List.of("", "BREAK", "true true false false"),
                    java.util.List.of("2 CONCURRENT ", "CONTINUE", "true true false true"))) {
                var rows = graph.run(load.formatted(mode.get(0), mode.get(1))).list();
                assertEquals(
                        mode.get(2),
                        rows.stream()
                                .map(row -> String.valueOf(row.get("committed").asBoolean()))
                                .collect(java.util.stream.Collectors.joining(" ")),
                        mode.toString());
                assertTrue(
                        rows.get(2).get("error").asString().contains("must have the property `email`"),
                        rows.get(2).toString());
                stored += mode.get(1).equals("BREAK") ? 2 : 3;
                assertEquals(stored, fixture.nodeCount(), mode.toString());
            }
            var failure = assertThrows(
                    org.neo4j.driver.exceptions.Neo4jException.class, () -> graph.run(load.formatted("", "FAIL")
                                    .replace(
                                            "REPORT STATUS AS s WITH i, s ORDER BY i RETURN i, s.committed AS committed, s.errorMessage AS error",
                                            ""))
                            .consume());
            assertTrue(failure.getMessage().contains("must have the property `email`"), failure.getMessage());
            assertEquals(stored + 2, fixture.nodeCount());
        }
    }

    @Test
    void aDeadlockStaysTransientAfterANewNameOrAnotherBatchButNotAfterAProtectedAction(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path home) throws Exception {
        var remaining = new java.util.concurrent.atomic.AtomicInteger();
        var observer = new org.dozerdb.security.AuthorizationLifecycle() {
            @Override
            public void initialized(org.dozerdb.security.AuthorizationLease lease) {}

            @Override
            public void beforeCommitPermission(org.dozerdb.security.AuthorizationLease lease) {
                if (remaining.get() > 0 && remaining.decrementAndGet() == 0)
                    throw org.neo4j.kernel.DeadlockDetectedException.deadlockDetected("injected");
            }
        };
        IndependentEffect.target.set(home.resolve("deadlock"));
        try (var fixture = new Fixture(new TraceControl(), observer);
                var graph = fixture.admin.session(SessionConfig.forDatabase("neo4j"))) {
            remaining.set(1);
            var named = assertThrows(
                    org.neo4j.driver.exceptions.TransientException.class,
                    () -> graph.run("CREATE (:NewLabel)").consume());
            assertEquals("Neo.TransientError.Transaction.DeadlockDetected", named.code(), named.getMessage());
            assertEquals(0, fixture.nodeCount());

            remaining.set(2);
            var rows = graph.run("UNWIND [1, 2, 3] AS i CALL (i) { CREATE (:Batch {row: i}) } IN TRANSACTIONS OF 1 ROW "
                            + "ON ERROR CONTINUE REPORT STATUS AS s RETURN s.committed AS committed")
                    .list(row -> row.get("committed").asBoolean());
            assertEquals(java.util.List.of(true, false, true), rows);
            assertEquals(2, fixture.nodeCount());

            // A driver repeats a transient failure by itself; the protected action must not run twice.
            var failure = assertThrows(org.neo4j.driver.exceptions.DatabaseException.class, () -> {
                try (var transaction = graph.beginTransaction()) {
                    transaction.run("CALL ordering.protectedEffect()").consume();
                    transaction.run("CREATE (:Batch)").consume();
                    remaining.set(1);
                    transaction.commit();
                }
            });
            assertEquals("Neo.DatabaseError.Transaction.TransactionCommitFailed", failure.code(), failure.getMessage());
            assertTrue(failure.getMessage().contains("COMMITTED_BUT_UNACKNOWLEDGED"), failure.getMessage());
            assertEquals(2, fixture.nodeCount());
        } finally {
            IndependentEffect.target.set(null);
        }
    }

    @Test
    void aConstraintRefusalAfterAProtectedActionSaysThatTheActionTookEffect(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path home) throws Exception {
        IndependentEffect.target.set(home.resolve("constraint"));
        try (var fixture = new Fixture();
                var graph = fixture.admin.session(SessionConfig.forDatabase("neo4j"))) {
            graph.run("CREATE CONSTRAINT required_email FOR (n:RequiredEmail) REQUIRE n.email IS NOT NULL")
                    .consume();
            var failure = assertThrows(org.neo4j.driver.exceptions.ClientException.class, () -> {
                try (var transaction = graph.beginTransaction()) {
                    transaction.run("CALL ordering.protectedEffect()").consume();
                    transaction.run("CREATE (:RequiredEmail)").consume();
                    transaction.commit();
                }
            });
            assertEquals("Neo.ClientError.Schema.ConstraintValidationFailed", failure.code(), failure.getMessage());
            assertTrue(failure.getMessage().startsWith("COMMITTED_BUT_UNACKNOWLEDGED"), failure.getMessage());
            assertTrue(failure.getMessage().contains("must have the property `email`"), failure.getMessage());
            assertEquals(0, fixture.nodeCount());
        } finally {
            IndependentEffect.target.set(null);
        }
    }

    @Test
    void noErrorHandlingRepeatsAProtectedActionThatAlreadyRan(@org.junit.jupiter.api.io.TempDir java.nio.file.Path home)
            throws Exception {
        var remaining = new java.util.concurrent.atomic.AtomicInteger();
        var observer = new org.dozerdb.security.AuthorizationLifecycle() {
            @Override
            public void initialized(org.dozerdb.security.AuthorizationLease lease) {}

            @Override
            public void beforeCommitPermission(org.dozerdb.security.AuthorizationLease lease) {
                if (remaining.get() > 0 && remaining.decrementAndGet() == 0)
                    throw org.neo4j.kernel.DeadlockDetectedException.deadlockDetected("injected");
            }
        };
        String batch = "UNWIND [1] AS i CALL (i) { %s } IN TRANSACTIONS OF 1 ROW ON ERROR CONTINUE "
                + "REPORT STATUS AS s RETURN s.committed AS committed, s.errorMessage AS error";
        try (var fixture = new Fixture(new TraceControl(), observer);
                var graph = fixture.admin.session(SessionConfig.forDatabase("neo4j"))) {
            graph.run("CREATE CONSTRAINT required_email FOR (n:RequiredEmail) REQUIRE n.email IS NOT NULL")
                    .consume();
            var refused = home.resolve("refused");
            IndependentEffect.target.set(refused);
            var row = graph.run(batch.formatted("CALL ordering.protectedEffect() CREATE (:RequiredEmail)"))
                    .single();
            assertFalse(row.get("committed").asBoolean());
            assertEquals("effect", java.nio.file.Files.readString(refused), row.toString());
            assertTrue(
                    row.get("error").asString().contains("A constraint imposed by the database was violated"),
                    row.toString());

            var deadlocked = home.resolve("deadlocked");
            IndependentEffect.target.set(deadlocked);
            remaining.set(1);
            var failure = assertThrows(org.neo4j.driver.exceptions.DatabaseException.class, () -> graph.run(
                            batch.formatted("CALL ordering.protectedEffect() CREATE (:Batch)"))
                    .list());
            assertEquals("effect", java.nio.file.Files.readString(deadlocked), failure.getMessage());
            assertEquals(0, fixture.nodeCount());
        } finally {
            IndependentEffect.target.set(null);
        }
    }

    @Test
    void trustedConstraintReconstructionDropsCallbackMessagesSuppressedAndMutableGqlCauses() {
        var injected = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        var observer = new org.dozerdb.security.AuthorizationLifecycle() {
            @Override
            public void initialized(org.dozerdb.security.AuthorizationLease lease) {}

            @Override
            public void beforeCommitPermission(org.dozerdb.security.AuthorizationLease lease) {
                var failure = injected.get();
                if (failure != null) AuthorizationOrderingIntegrationTest.<RuntimeException>throwUnchecked(failure);
            }
        };
        try (var fixture = new Fixture(new TraceControl(), observer);
                var graph = fixture.admin.session(SessionConfig.forDatabase("neo4j"))) {
            graph.run("CREATE CONSTRAINT required_email FOR (n:RequiredEmail) REQUIRE n.email IS NOT NULL")
                    .consume();
            var names =
                    fixture.api("neo4j").getDependencyResolver().resolveDependency(org.neo4j.token.TokenHolders.class);
            var descriptor = org.neo4j.internal.schema.constraints.ConstraintDescriptorFactory.existsForLabel(
                    false, names.labelForName("RequiredEmail"), names.propertyForName("email"));
            var untrustedNames = new org.neo4j.common.TokenNameLookup() {
                public String labelGetName(int id) {
                    return "callback-gql-label-canary";
                }

                public String propertyKeyGetName(int id) {
                    return "callback-gql-property-canary";
                }

                public String relationshipTypeGetName(int id) {
                    return "callback-gql-type-canary";
                }
            };
            var nativeFailure =
                    org.neo4j.kernel.api.exceptions.schema.NodePropertyExistenceException.propertyPresenceViolation(
                            (org.neo4j.internal.schema.LabelSchemaDescriptor) descriptor.schema(),
                            untrustedNames,
                            descriptor,
                            org.neo4j.internal.kernel.api.exceptions.schema.ConstraintValidationException.Phase
                                    .VALIDATION,
                            42);
            ((org.neo4j.gqlstatus.ErrorGqlStatusObjectImplementation) nativeFailure.gqlStatusObject())
                    .setCause(org.neo4j.gqlstatus.GqlHelper.get50N00(
                            "callback-gql-title-canary", "callback-gql-message-canary"));
            var wrapper = new org.neo4j.internal.kernel.api.exceptions.ConstraintViolationTransactionFailureException(
                    "callback-wrapper-message-canary", nativeFailure);
            wrapper.addSuppressed(new IllegalStateException("callback-suppressed-canary"));
            injected.set(wrapper);
            var failure = assertThrows(org.neo4j.driver.exceptions.Neo4jException.class, () -> graph.run("CREATE ()")
                    .consume());
            injected.set(null);
            assertTrue(failure.getMessage().contains("must have the property `email`"), failure.getMessage());
            for (var cursor = failure;
                    cursor != null;
                    cursor = cursor.gqlCause().orElse(null)) {
                var text = new java.io.StringWriter();
                cursor.printStackTrace(new java.io.PrintWriter(text));
                String all = text + cursor.statusDescription() + cursor.diagnosticRecord();
                assertFalse(all.contains("callback-gql-label-canary"), all);
                assertFalse(all.contains("callback-gql-property-canary"), all);
                assertFalse(all.contains("callback-gql-type-canary"), all);
                assertFalse(all.contains("callback-gql-title-canary"), all);
                assertFalse(all.contains("callback-gql-message-canary"), all);
                assertFalse(all.contains("callback-wrapper-message-canary"), all);
                assertFalse(all.contains("callback-suppressed-canary"), all);
            }
            var unique = new org.neo4j.kernel.api.exceptions.schema.UniquePropertyValueValidationException(
                    org.neo4j.internal.schema.constraints.ConstraintDescriptorFactory.uniqueForLabel(
                            names.labelForName("RequiredEmail"), names.propertyForName("email")),
                    org.neo4j.internal.kernel.api.exceptions.schema.ConstraintValidationException.Phase.VALIDATION,
                    new IllegalStateException("callback-unique-reason-canary"),
                    names);
            injected.set(new org.neo4j.internal.kernel.api.exceptions.ConstraintViolationTransactionFailureException(
                    "callback-unique-wrapper-canary", unique));
            var arbitrary = assertThrows(org.neo4j.driver.exceptions.Neo4jException.class, () -> graph.run("CREATE ()")
                    .consume());
            injected.set(null);
            assertTrue(arbitrary.getMessage().contains("CANCELLED_BEFORE_EFFECT"), arbitrary.getMessage());
            assertFalse(arbitrary.containsGqlStatus("22N79"));
            assertFalse(arbitrary.getMessage().contains("callback-unique"));
            assertEquals(0, fixture.nodeCount());
        } finally {
            injected.set(null);
        }
    }

    private static <E extends Throwable> void throwUnchecked(Throwable failure) throws E {
        throw (E) failure;
    }

    @Test
    void completedReadOnlyOrRevertedChildDoesNotInventAnIndependentChangedEffect() throws Exception {
        try (var fixture = new Fixture()) {
            for (boolean reverted : new boolean[] {false, true}) {
                try (var parent =
                        fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, fixture.login())) {
                    var parentKernel = parent.kernelTransaction();
                    try (var child = fixture.api("neo4j")
                            .beginTransaction(KernelTransaction.Type.EXPLICIT, parent.securityContext())) {
                        if (reverted) child.createNode().delete();
                        child.commit();
                    }
                    fixture.policy(reaching("after_logical_child_" + reverted));
                    var failure = assertThrows(
                            RuntimeException.class, () -> parentKernel.commit(KernelTransaction.NO_MONITOR));
                    assertTrue(failure.getMessage().contains("CANCELLED_BEFORE_EFFECT"), failure.getMessage());
                }
            }
            assertEquals(0, fixture.nodeCount());
        }
    }

    @Test
    void outerRefusalRetainsAnIndependentChildCommitThatEnteredWithoutAReceipt() throws Exception {
        var barrier = new Barrier();
        var armed = new java.util.concurrent.atomic.AtomicBoolean();
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        var observer = new org.dozerdb.security.AuthorizationLifecycle() {
            public void initialized(org.dozerdb.security.AuthorizationLease lease) {}

            public void commitPermitted(org.dozerdb.security.AuthorizationLease lease) {
                if (armed.compareAndSet(true, false)) barrier.pause();
            }
        };
        try (var fixture = new Fixture(new TraceControl(), observer);
                var parent = fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, fixture.login())) {
            var parentKernel = parent.kernelTransaction();
            var origin = parent.securityContext();
            var child = executor.submit(() -> {
                try (var transaction = fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, origin)) {
                    transaction.createNode();
                    armed.set(true);
                    transaction.commit();
                }
            });
            try {
                barrier.awaitEntry();
                fixture.policy(reaching("while_child_commit_entered"));
                var failure =
                        assertThrows(RuntimeException.class, () -> parentKernel.commit(KernelTransaction.NO_MONITOR));
                assertTrue(failure.getMessage().contains("UNCERTAIN"), failure.getMessage());
                assertTrue(failure.getMessage().contains("independent"), failure.getMessage());
            } finally {
                barrier.release.countDown();
                child.get(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS);
            }
            assertEquals(1, fixture.nodeCount());
        } finally {
            barrier.release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    @Test
    void registeredChildRetainsItsEarlierFinalPermissionWhenParentIsRevoked() throws Exception {
        registeredChildOrdering(false, null);
    }

    @Test
    void registeredChildFinalPermissionDoesNotOverrideManualParentTermination() throws Exception {
        registeredChildOrdering(false, org.neo4j.kernel.api.exceptions.Status.Transaction.Terminated);
    }

    @Test
    void registeredChildCannotObtainFinalPermissionAfterParentRevocation() throws Exception {
        registeredChildOrdering(true, null);
    }

    @Test
    void registeredChildFinalPermissionDoesNotOverrideTimeoutParentTermination() throws Exception {
        registeredChildOrdering(false, org.neo4j.kernel.api.exceptions.Status.Transaction.TransactionTimedOut);
    }

    private void registeredChildOrdering(boolean beforePermit, org.neo4j.kernel.api.exceptions.Status terminationReason)
            throws Exception {
        boolean manualTermination = terminationReason != null;
        var barrier = new Barrier();
        var armed = new java.util.concurrent.atomic.AtomicBoolean();
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        var observer = new org.dozerdb.security.AuthorizationLifecycle() {
            public void initialized(org.dozerdb.security.AuthorizationLease lease) {}

            public void beforeCommitPermission(org.dozerdb.security.AuthorizationLease lease) {
                if (beforePermit && armed.compareAndSet(true, false)) barrier.pause();
            }

            public void commitPermitted(org.dozerdb.security.AuthorizationLease lease) {
                if (!beforePermit && armed.compareAndSet(true, false)) barrier.pause();
            }
        };
        try (var fixture = new Fixture(new TraceControl(), observer);
                var parent = fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, fixture.login())) {
            var factory = org.neo4j.kernel.impl.query.Neo4jTransactionalContextFactory.create(
                    new org.neo4j.cypher.internal.javacompat.GraphDatabaseCypherService(fixture.api("neo4j")));
            var context = factory.newContext(
                    parent,
                    "RETURN 1",
                    org.neo4j.values.virtual.VirtualValues.EMPTY_MAP,
                    org.neo4j.kernel.impl.query.QueryExecutionConfiguration.DEFAULT_CONFIG);
            try {
                var child = executor.submit(() -> {
                    var linked = context.contextWithNewTransaction();
                    try {
                        linked.transaction().createNode();
                        armed.set(true);
                        linked.commit();
                    } finally {
                        linked.close();
                    }
                });
                try {
                    barrier.awaitEntry();
                    if (manualTermination) parent.kernelTransaction().markForTermination(terminationReason);
                    else fixture.policy(reaching("while_registered_child_permitted"));
                    assertTrue(parent.terminationReason().isPresent(), "Parent without a permit is cancelled");
                } finally {
                    barrier.release.countDown();
                    if (beforePermit || manualTermination)
                        assertThrows(
                                java.util.concurrent.ExecutionException.class,
                                () -> child.get(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS));
                    else child.get(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS);
                }
                assertEquals(
                        beforePermit || manualTermination ? 0 : 1,
                        fixture.nodeCount(),
                        "Only an earlier final permission may finish after policy revocation");
            } finally {
                context.close();
            }
        } finally {
            barrier.release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    @Test
    void automaticTokenApplyFailureReportsUncertaintyAndRecoversItsIndependentEffect(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path home) throws Exception {
        var trace = new TraceControl();
        try (var fixture = new Fixture(trace, org.dozerdb.security.AuthorizationLifecycle.NONE, home, true);
                var session = fixture.admin.session(SessionConfig.forDatabase("neo4j"))) {
            trace.arm("neo4j", "AFTER_APPLY", () -> {
                throw new IllegalStateException("Injected automatic-token apply completion failure");
            });
            var failure = assertThrows(
                    org.neo4j.driver.exceptions.Neo4jException.class,
                    () -> session.run("CREATE (:IndependentTokenFailure)").consume());
            assertTrue(failure.getMessage().contains("UNCERTAIN"), failure.getMessage());
        }
        try (var recovered =
                        new Fixture(new TraceControl(), org.dozerdb.security.AuthorizationLifecycle.NONE, home, false);
                var fresh =
                        recovered.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, recovered.login())) {
            assertTrue(fresh.kernelTransaction().tokenRead().nodeLabel("IndependentTokenFailure") >= 0);
            assertEquals(
                    0, recovered.nodeCount(), "An independent token effect is distinct from the outer graph write");
            assertTrue(fresh.kernelTransaction().tokenWrite().labelGetOrCreateForName("AfterTokenFailure") >= 0);
        }
    }

    @Test
    void automaticTokenScopesClearAfterFailureAndCannotServeReentryOrAnotherBorrower() throws Exception {
        var active = new java.util.concurrent.atomic.AtomicReference<KernelTransaction>();
        var armed = new java.util.concurrent.atomic.AtomicBoolean();
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        var observer = new org.dozerdb.security.AuthorizationLifecycle() {
            public void initialized(org.dozerdb.security.AuthorizationLease lease) {}

            public void beforeTokenPermission(org.dozerdb.security.AuthorizationLease lease) {
                checks.incrementAndGet();
                if (armed.compareAndSet(true, false)) {
                    assertThrows(
                            IllegalStateException.class,
                            () -> ((org.neo4j.kernel.impl.api.KernelTransactionImplementation) active.get())
                                    .ensureValid());
                    assertThrows(
                            IllegalStateException.class,
                            () -> active.get().tokenWrite().labelGetOrCreateForName("UnrelatedScopeWork"));
                }
            }
        };
        try (var fixture = new Fixture(new TraceControl(), observer)) {
            fixture.policy("CREATE USER token_reader SET PASSWORD '" + PASSWORD + "' CHANGE NOT REQUIRED");
            fixture.policy("GRANT ROLE reader TO token_reader");
            checks.set(0);
            org.neo4j.internal.kernel.api.TokenWrite retained;
            KernelTransaction old;
            try (var transaction =
                    fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, fixture.login())) {
                old = transaction.kernelTransaction();
                retained = old.tokenWrite();
                active.set(old);
                assertThrows(org.neo4j.exceptions.KernelException.class, () -> retained.labelGetOrCreateForName(null));
                assertEquals(0, checks.get(), "Validation refusal precedes token effect admission");
                armed.set(true);
                retained.labelGetOrCreateForName("ScopePrimary");
                assertThrows(
                        IllegalArgumentException.class,
                        () -> retained.propertyKeyGetOrCreateForNames(new String[] {"Mismatch"}, new int[0]));
                retained.propertyKeyGetOrCreateForNames(
                        new String[] {"ScopeProperty", "ScopePropertyExtra"}, new int[2]);
                assertEquals(2, checks.get());
                transaction.commit();
            }
            var held = new java.util.ArrayList<org.neo4j.kernel.impl.coreapi.InternalTransaction>();
            try {
                org.neo4j.kernel.impl.coreapi.InternalTransaction reused = null;
                for (int attempt = 0; attempt < 15; attempt++) {
                    var next = fixture.api("neo4j")
                            .beginTransaction(KernelTransaction.Type.EXPLICIT, fixture.login("token_reader"));
                    held.add(next);
                    if (next.kernelTransaction() == old) {
                        reused = next;
                        break;
                    }
                }
                assertNotNull(reused, "Exercise actual pooled-kernel reuse by another principal");
                assertThrows(RuntimeException.class, () -> retained.labelGetOrCreateForName("ScopePrimary"));
                assertTrue(reused.kernelTransaction().tokenWrite().labelGetOrCreateForName("ScopePrimary") >= 0);
                var current = reused.kernelTransaction().tokenWrite();
                assertThrows(
                        org.neo4j.graphdb.security.AuthorizationViolationException.class,
                        () -> current.labelGetOrCreateForName("ReaderMustNotCreate"));
                assertEquals(2, checks.get(), "Native token privilege denial must not grant a maintenance permission");
                reused.commit();
            } finally {
                for (var transaction : held) transaction.close();
            }
            try (var fresh = fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, fixture.login())) {
                assertEquals(-1, fresh.kernelTransaction().tokenRead().nodeLabel("UnrelatedScopeWork"));
                assertEquals(-1, fresh.kernelTransaction().tokenRead().nodeLabel("ReaderMustNotCreate"));
            }
        }
    }

    @Test
    void automaticTokenCreationCannotReceivePermissionAfterPublication() throws Exception {
        automaticTokenOrdering(false);
    }

    @Test
    void earlierAutomaticTokenPermissionMayFinishAndItsReceiptSurvivesOuterRefusal() throws Exception {
        automaticTokenOrdering(true);
    }

    private static void automaticTokenOrdering(boolean permissionFirst) throws Exception {
        var active = new java.util.concurrent.atomic.AtomicReference<Barrier>();
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        var observer = new org.dozerdb.security.AuthorizationLifecycle() {
            public void initialized(org.dozerdb.security.AuthorizationLease lease) {}

            private void pause() {
                var barrier = active.getAndSet(null);
                if (barrier != null) barrier.pause();
            }

            public void beforeTokenPermission(org.dozerdb.security.AuthorizationLease lease) {
                if (!permissionFirst) pause();
            }

            public void tokenPermitted(org.dozerdb.security.AuthorizationLease lease) {
                if (permissionFirst) pause();
            }
        };
        try (var fixture = new Fixture(new TraceControl(), observer)) {
            for (String family :
                    new String[] {"label", "labelMany", "property", "propertyMany", "relationship", "relationshipMany"
                    }) {
                var login = fixture.login();
                var barrier = new Barrier();
                String name = "Automatic_" + family;
                var creation = executor.submit(() -> {
                    try (var transaction =
                            fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, login)) {
                        var kernel = transaction.kernelTransaction();
                        org.neo4j.internal.kernel.api.TokenWrite tokens =
                                family.endsWith("Many") ? kernel.token() : kernel.tokenWrite();
                        active.set(barrier);
                        try {
                            createToken(tokens, family, name);
                            if (permissionFirst)
                                return (Object) assertThrows(
                                        RuntimeException.class, () -> kernel.commit(KernelTransaction.NO_MONITOR));
                            return (Object) Boolean.TRUE;
                        } catch (RuntimeException refused) {
                            return refused;
                        }
                    }
                });
                try {
                    barrier.awaitEntry();
                    fixture.policy(reaching("automatic_" + family.toLowerCase()));
                } finally {
                    barrier.release.countDown();
                }
                var result = creation.get(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS);
                var failure = assertInstanceOf(RuntimeException.class, result);
                if (permissionFirst)
                    assertTrue(failure.getMessage().contains("COMMITTED_BUT_UNACKNOWLEDGED"), failure.getMessage());
                try (var fresh =
                        fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, fixture.login())) {
                    assertEquals(
                            permissionFirst, tokenId(fresh.kernelTransaction().tokenRead(), family, name) >= 0, family);
                    if (family.endsWith("Many"))
                        assertEquals(
                                permissionFirst,
                                tokenId(fresh.kernelTransaction().tokenRead(), family, name + "_extra") >= 0,
                                family);
                }
            }
        } finally {
            var remaining = active.getAndSet(null);
            if (remaining != null) remaining.release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    private static void createToken(org.neo4j.internal.kernel.api.TokenWrite tokens, String family, String name)
            throws Exception {
        var names = new String[] {name, name + "_extra"};
        var ids = new int[2];
        switch (family) {
            case "label" -> tokens.labelGetOrCreateForName(name);
            case "labelMany" -> tokens.labelGetOrCreateForNames(names, ids);
            case "property" -> tokens.propertyKeyGetOrCreateForName(name);
            case "propertyMany" -> tokens.propertyKeyGetOrCreateForNames(names, ids);
            case "relationship" -> tokens.relationshipTypeGetOrCreateForName(name);
            case "relationshipMany" -> tokens.relationshipTypeGetOrCreateForNames(names, ids);
            default -> throw new AssertionError(family);
        }
    }

    private static int tokenId(org.neo4j.internal.kernel.api.TokenRead tokens, String family, String name) {
        if (family.startsWith("label")) return tokens.nodeLabel(name);
        if (family.startsWith("property")) return tokens.propertyKey(name);
        return tokens.relationshipType(name);
    }

    @Test
    void outerRefusalRetainsTheKnownIndependentProtectedEffectOutcome(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path home) throws Exception {
        var marker = home.resolve("independent-effect");
        IndependentEffect.target.set(marker);
        try (var fixture = new Fixture();
                var outer = fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, fixture.login())) {
            outer.execute("CALL ordering.protectedEffect()").close();
            assertEquals("effect", java.nio.file.Files.readString(marker));
            var kernel = outer.kernelTransaction();
            fixture.policy(reaching("after_independent_effect"));
            var failure = assertThrows(RuntimeException.class, () -> kernel.commit(KernelTransaction.NO_MONITOR));
            assertTrue(failure.getMessage().contains("COMMITTED_BUT_UNACKNOWLEDGED"), failure.getMessage());
            assertTrue(failure.getMessage().contains("independent"), failure.getMessage());
            assertEquals(0, fixture.nodeCount());
        } finally {
            IndependentEffect.target.set(null);
        }
    }

    @Test
    void anAdministratorProcedureIsRefusedOnceThePolicyChangedUnderItsTransaction(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path home) throws Exception {
        var marker = home.resolve("effect");
        IndependentEffect.target.set(marker);
        try (var fixture = new Fixture();
                var outer = fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, fixture.login())) {
            fixture.policy(reaching("after_admission"));
            assertThrows(RuntimeException.class, () -> outer.execute("CALL ordering.protectedEffect()")
                    .close());
            assertFalse(
                    java.nio.file.Files.exists(marker),
                    "An authorization that has ended must not run an administrator procedure");
        } finally {
            IndependentEffect.target.set(null);
        }
    }

    /**
     * The policy changes while an administrator procedure is producing its first row. That step may finish; the
     * next one is refused, and the security log says refused, not failed with possible effects.
     */
    @Test
    void anAdministratorProcedureStepRefusedAfterItsAuthorizationEndedIsLoggedAsRefused(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path home) throws Exception {
        var log = org.dozerdb.security.SecurityLogFile.in(home.resolve("logs"));
        try (var fixture = new Fixture(
                        new TraceControl(),
                        org.dozerdb.security.AuthorizationLifecycle.NONE,
                        null,
                        true,
                        log.configuration());
                var session = fixture.admin.session(SessionConfig.forDatabase("neo4j"))) {
            fixture.policy("CREATE USER second SET PASSWORD '" + PASSWORD + "' CHANGE NOT REQUIRED");
            fixture.policy("GRANT ROLE admin TO second");
            StepwiseEffect.betweenSteps.set(() -> {
                try (var other = GraphDatabase.driver(fixture.server.boltURI(), AuthTokens.basic("second", PASSWORD));
                        var system = other.session(SessionConfig.forDatabase("system"))) {
                    system.run(reaching("changed_midway")).consume();
                }
            });
            assertThrows(
                    org.neo4j.driver.exceptions.Neo4jException.class,
                    () -> session.run("CALL ordering.stepwiseEffect()").list());
            assertEquals(1, StepwiseEffect.steps.get(), "the step after the policy change ran");
            var outcomes = log.actionEvents().stream()
                    .filter(event -> "ordering.stepwiseEffect".equals(event.get("action")))
                    .map(event -> event.get("outcome") + " " + event.get("reason"))
                    .toList();
            assertEquals(
                    java.util.List.of("COMPLETED PRIVILEGED_ACTION", "REFUSED AUTHORIZATION_ENDED"),
                    outcomes,
                    log.text());
        } finally {
            StepwiseEffect.betweenSteps.set(null);
            StepwiseEffect.steps.set(0);
        }
    }

    /**
     * A step that meets a policy change still committing is turned away to be retried. That is no end of the
     * caller's authorization, and the security log does not say it is.
     */
    @Test
    void anAdministratorProcedureStepTurnedAwayByAPendingPolicyChangeIsNotLoggedAsEnded(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path home) throws Exception {
        var log = org.dozerdb.security.SecurityLogFile.in(home.resolve("logs"));
        var armed = new java.util.concurrent.atomic.AtomicBoolean();
        var pending = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        // Registered after the policy's own listener: it holds a policy change between reservation and commit.
        var holder = new org.neo4j.graphdb.event.TransactionEventListenerAdapter<Object>() {
            @Override
            public Object beforeCommit(
                    org.neo4j.graphdb.event.TransactionData data,
                    org.neo4j.graphdb.Transaction transaction,
                    org.neo4j.graphdb.GraphDatabaseService database)
                    throws Exception {
                if (armed.compareAndSet(true, false)) {
                    pending.countDown();
                    release.await(2 * WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS);
                }
                return null;
            }
        };
        Thread change = null;
        try (var fixture = new Fixture(
                        new TraceControl(),
                        org.dozerdb.security.AuthorizationLifecycle.NONE,
                        null,
                        true,
                        log.configuration());
                var session = fixture.admin.session(SessionConfig.forDatabase("neo4j"))) {
            fixture.api("system")
                    .getDependencyResolver()
                    .resolveDependency(org.neo4j.kernel.internal.event.GlobalTransactionEventListeners.class)
                    .registerTransactionEventListener("system", holder);
            var changing = new Thread(() -> fixture.api("system").executeTransactionally("CREATE ROLE held_midway"));
            change = changing;
            StepwiseEffect.betweenSteps.set(() -> {
                armed.set(true);
                changing.start();
                try {
                    assertTrue(
                            pending.await(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS),
                            "no pending policy change");
                } catch (InterruptedException interrupted) {
                    throw new IllegalStateException(interrupted);
                }
            });
            try {
                assertThrows(
                        org.neo4j.driver.exceptions.Neo4jException.class,
                        () -> session.run("CALL ordering.stepwiseEffect()").list());
            } finally {
                release.countDown();
            }
            assertEquals(1, StepwiseEffect.steps.get(), "the step after the pending change ran");
            var lines = log.actionEvents().stream()
                    .filter(event -> "ordering.stepwiseEffect".equals(event.get("action")))
                    .map(event -> event.get("outcome") + " " + event.get("reason"))
                    .toList();
            assertEquals(
                    java.util.List.of("COMPLETED PRIVILEGED_ACTION", "REFUSED POLICY_CHANGE_PENDING"),
                    lines,
                    log.text());
        } finally {
            release.countDown();
            if (change != null) change.join(WaitLimit.MILLIS);
            StepwiseEffect.betweenSteps.set(null);
            StepwiseEffect.steps.set(0);
        }
    }

    /** An administrator procedure whose rows are produced one step at a time, with a hook inside the first step. */
    public static final class StepwiseEffect {
        static final java.util.concurrent.atomic.AtomicReference<Runnable> betweenSteps =
                new java.util.concurrent.atomic.AtomicReference<>();
        static final java.util.concurrent.atomic.AtomicInteger steps = new java.util.concurrent.atomic.AtomicInteger();

        public static final class Step {
            public long step;

            Step(long step) {
                this.step = step;
            }
        }

        @org.neo4j.procedure.Procedure(name = "ordering.stepwiseEffect", mode = org.neo4j.procedure.Mode.DBMS)
        @org.neo4j.procedure.Admin
        public java.util.stream.Stream<Step> steps() {
            return java.util.stream.Stream.iterate(1L, step -> step <= 3, step -> step + 1)
                    .map(step -> {
                        steps.incrementAndGet();
                        var hook = betweenSteps.get();
                        if (step == 1 && hook != null) hook.run();
                        return new Step(step);
                    });
        }
    }

    public static final class IndependentEffect {
        static final java.util.concurrent.atomic.AtomicReference<java.nio.file.Path> target =
                new java.util.concurrent.atomic.AtomicReference<>();

        @org.neo4j.procedure.Procedure(name = "ordering.protectedEffect", mode = org.neo4j.procedure.Mode.DBMS)
        @org.neo4j.procedure.Admin
        public void effect() throws java.io.IOException {
            java.nio.file.Files.writeString(
                    java.util.Objects.requireNonNull(target.get()),
                    "effect",
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
        }
    }

    @Test
    void allSixDataAndSchemaWriteStateTransitionsRetainTheirKernelBehavior() throws Exception {
        try (var fixture = new Fixture()) {
            for (String initial : new String[] {"none", "data", "schema"}) {
                for (String next : new String[] {"data", "schema"}) {
                    String prefix = "transition_" + initial + "_" + next;
                    try (var transaction =
                            fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, fixture.login())) {
                        if (initial.equals("data")) transaction.createNode();
                        if (initial.equals("schema"))
                            transaction
                                    .schema()
                                    .indexFor(org.neo4j.graphdb.Label.label(prefix))
                                    .on("first")
                                    .withName(prefix + "_first")
                                    .create();
                        org.junit.jupiter.api.function.Executable change = () -> {
                            if (next.equals("data")) transaction.createNode();
                            else
                                transaction
                                        .schema()
                                        .indexFor(org.neo4j.graphdb.Label.label(prefix))
                                        .on("second")
                                        .withName(prefix + "_second")
                                        .create();
                        };
                        if (!initial.equals("none") && !initial.equals(next)) {
                            var failure = assertThrows(RuntimeException.class, change);
                            assertTrue(
                                    failure.getMessage()
                                            .contains("Cannot perform " + next
                                                    + " updates in a transaction that has performed " + initial
                                                    + " updates."),
                                    failure.getMessage());
                            Throwable cause = failure;
                            while (cause != null
                                    && !(cause
                                            instanceof
                                            org.neo4j.internal.kernel.api.exceptions
                                                    .InvalidTransactionTypeKernelException)) cause = cause.getCause();
                            var original = assertInstanceOf(
                                    org.neo4j.internal.kernel.api.exceptions.InvalidTransactionTypeKernelException
                                            .class,
                                    cause);
                            assertEquals(
                                    org.neo4j.kernel.api.exceptions.Status.Transaction.ForbiddenDueToTransactionType,
                                    original.status());
                        } else {
                            assertDoesNotThrow(change);
                            transaction.commit();
                        }
                    }
                }
            }
            assertEquals(3, fixture.nodeCount());
            try (var graph = fixture.admin.session(SessionConfig.forDatabase("neo4j"))) {
                assertEquals(
                        3,
                        graph.run("SHOW INDEXES YIELD name WHERE name STARTS WITH 'transition_' RETURN count(*) AS n")
                                .single()
                                .get("n")
                                .asLong());
            }
        }
    }

    @Test
    void concurrentPolicyWriterCannotCommitAStaleGenerationAfterThePublisherFinishes() throws Exception {
        var trace = new TraceControl();
        var barrier = new Barrier();
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try (var fixture = new Fixture(trace);
                var first = fixture.api("system").beginTransaction(KernelTransaction.Type.EXPLICIT, fixture.login());
                var second = fixture.api("system").beginTransaction(KernelTransaction.Type.EXPLICIT, fixture.login())) {
            first.execute("CREATE ROLE first_writer").close();
            var entered = new java.util.concurrent.CountDownLatch(1);
            var conflicting = executor.submit(() -> assertThrows(RuntimeException.class, () -> {
                entered.countDown();
                second.execute("CREATE ROLE second_writer").close();
                second.kernelTransaction().commit(KernelTransaction.NO_MONITOR);
            }));
            assertTrue(entered.await(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS));
            var publication = executor.submit(() -> {
                trace.armForCurrentThread("system", "AFTER_LOG", barrier::pause);
                first.commit();
            });
            try {
                barrier.awaitEntry();
                assertFalse(conflicting.isDone(), "The earlier policy write lock is still held by the publisher");
            } finally {
                barrier.release.countDown();
                publication.get(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS);
            }
            conflicting.get(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS);
            try (var system = fixture.admin.session(SessionConfig.forDatabase("system"))) {
                assertEquals(
                        java.util.List.of("first_writer"),
                        system.run("SHOW ROLES YIELD role WHERE role IN ['first_writer', 'second_writer'] RETURN role")
                                .list(row -> row.get("role").asString()));
            }
            fixture.policy("CREATE ROLE after_conflicting_writers");
        } finally {
            barrier.release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    @Test
    void embeddedFactorySupportsUpstreamFirstClasspathAndRefusesAPreloadedForeignKernel(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path home) throws Exception {
        // Find the real pinned dependency; never manufacture or mutate an upstream JAR.
        String upstream = upstreamKernelJar();
        for (String mode : new String[] {"factory", "preloaded-factory"}) {
            var output = home.resolve(mode + ".log");
            var child = new ProcessBuilder(WaitLimit.childJvm(
                            "-Xmx256m",
                            "--add-opens=java.base/java.nio=ALL-UNNAMED",
                            "-cp",
                            upstream + java.io.File.pathSeparator + System.getProperty("java.class.path"),
                            OriginProcess.class.getName(),
                            mode))
                    .redirectErrorStream(true)
                    .redirectOutput(output.toFile())
                    .start();
            try {
                assertTrue(child.waitFor(3 * WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS));
                String messages = java.nio.file.Files.readString(output);
                if (mode.equals("factory")) assertEquals(0, child.exitValue(), messages);
                else {
                    assertNotEquals(0, child.exitValue(), messages);
                    assertTrue(messages.contains("incompatible origin"), messages);
                }
            } finally {
                if (child.isAlive()) {
                    child.destroyForcibly();
                    child.waitFor();
                }
            }
        }
    }

    /** The pinned upstream kernel JAR, found through a kernel class the lifecycle overlay does not define. */
    private static String upstreamKernelJar() throws Exception {
        var jar = java.nio.file.Path.of(org.neo4j.kernel.impl.api.KernelStatement.class
                .getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI());
        assertTrue(jar.getFileName().toString().startsWith("neo4j-kernel-"), jar.toString());
        try (var archive = new java.util.jar.JarFile(jar.toFile())) {
            assertNotNull(
                    archive.getEntry("org/neo4j/kernel/impl/api/KernelTransactionImplementation.class"),
                    "The upstream JAR must hold the foreign copy of the overlaid classes");
        }
        return jar.toString();
    }

    public static final class OriginProcess {
        public static void main(String[] arguments) throws Exception {
            if (arguments.length != 0 && arguments[0].startsWith("preloaded"))
                Class.forName(
                        "org.neo4j.kernel.impl.api.KernelTransactionImplementation",
                        false,
                        OriginProcess.class.getClassLoader());
            if (arguments.length != 0 && !arguments[0].endsWith("factory")) {
                // Reflection keeps the fixture itself from resolving any kernel family before the bootstrap.
                var install = Class.forName("org.neo4j.kernel.impl.api.KernelLifecycleBootstrap")
                        .getMethod("install");
                install.invoke(null);
                install.invoke(null);
            }
            try (var server = org.neo4j.harness.DozerDbBuilders.newInProcessBuilder()
                    .withDisabledServer()
                    .build()) {
                server.databaseManagementService().database("neo4j");
            }
        }
    }

    @Test
    void earlyBootstrapIsIdempotentAndRefusesAnAlreadyLoadedForeignKernel(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path home) throws Exception {
        String upstream = upstreamKernelJar();
        for (String mode : new String[] {"bootstrap", "preloaded"}) {
            var output = home.resolve(mode + ".log");
            var child = new ProcessBuilder(WaitLimit.childJvm(
                            "-Xmx256m",
                            "--add-opens=java.base/java.nio=ALL-UNNAMED",
                            "-cp",
                            upstream + java.io.File.pathSeparator + System.getProperty("java.class.path"),
                            OriginProcess.class.getName(),
                            mode))
                    .redirectErrorStream(true)
                    .redirectOutput(output.toFile())
                    .start();
            try {
                assertTrue(child.waitFor(3 * WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS));
                String messages = java.nio.file.Files.readString(output);
                if (mode.equals("bootstrap")) assertEquals(0, child.exitValue(), messages);
                else {
                    assertNotEquals(0, child.exitValue(), messages);
                    assertTrue(messages.contains("incompatible origin"), messages);
                }
            } finally {
                if (child.isAlive()) {
                    child.destroyForcibly();
                    child.waitFor();
                }
            }
        }
    }

    @Test
    void tamperedOwningArtifactRefusesBootstrapBeforeKernelInitialization(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path home) throws Exception {
        var source = java.nio.file.Path.of(org.dozerdb.security.KernelLifecycleIntegrity.class
                .getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI());
        for (String fault : new String[] {"bytes", "manifest"}) {
            var artifact = home.resolve(fault + ".jar");
            var contents = new java.util.TreeMap<String, byte[]>();
            if (java.nio.file.Files.isDirectory(source)) {
                try (var paths = java.nio.file.Files.walk(source)) {
                    for (var path : paths.filter(java.nio.file.Files::isRegularFile)
                            .sorted()
                            .toList())
                        contents.put(
                                source.relativize(path).toString().replace(java.io.File.separatorChar, '/'),
                                java.nio.file.Files.readAllBytes(path));
                }
            } else {
                try (var jar = new java.util.jar.JarFile(source.toFile())) {
                    for (var entry :
                            jar.stream().filter(item -> !item.isDirectory()).toList()) {
                        try (var bytes = jar.getInputStream(entry)) {
                            contents.put(entry.getName(), bytes.readAllBytes());
                        }
                    }
                }
            }
            String target = fault.equals("bytes")
                    ? "org/neo4j/kernel/impl/api/KernelTransactionImplementation$CommandDecorator.class"
                    : "META-INF/dozerdb/kernel-lifecycle.sha256";
            byte[] original = assertDoesNotThrow(() -> java.util.Objects.requireNonNull(contents.get(target), target));
            byte[] corrupted;
            if (fault.equals("bytes")) {
                corrupted = original.clone();
                corrupted[corrupted.length - 1] ^= 1;
            } else {
                corrupted = new String(original, java.nio.charset.StandardCharsets.UTF_8)
                        .lines()
                        .skip(1)
                        .collect(java.util.stream.Collectors.joining("\n", "", "\n"))
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            }
            assertFalse(
                    java.util.Arrays.equals(original, corrupted), "Fixture must corrupt its actual owning artifact");
            contents.put(target, corrupted);
            try (var output = new java.util.jar.JarOutputStream(java.nio.file.Files.newOutputStream(artifact))) {
                for (var entry : contents.entrySet()) {
                    output.putNextEntry(new java.util.jar.JarEntry(entry.getKey()));
                    output.write(entry.getValue());
                    output.closeEntry();
                }
            }
            var log = home.resolve(fault + ".log");
            long started = System.nanoTime();
            var child = new ProcessBuilder(WaitLimit.childJvm(
                            "-Xmx256m",
                            "-cp",
                            artifact + java.io.File.pathSeparator + System.getProperty("java.class.path"),
                            OriginProcess.class.getName(),
                            "bootstrap"))
                    .redirectErrorStream(true)
                    .redirectOutput(log.toFile())
                    .start();
            try {
                boolean exited = child.waitFor(3 * WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS);
                // Each child took about two minutes in loaded runs; the log shows which one and how long.
                System.err.println("[child] tampered " + fault + ": " + (exited ? "exited" : "still running")
                        + " after " + java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                        + " ms");
                assertTrue(exited);
                String messages = java.nio.file.Files.readString(log);
                assertNotEquals(0, child.exitValue(), messages);
                assertTrue(
                        messages.contains(
                                fault.equals("bytes")
                                        ? "Lifecycle class bytes differ"
                                        : "class family is incomplete or changed"),
                        messages);
            } finally {
                if (child.isAlive()) {
                    child.destroyForcibly();
                    child.waitFor();
                }
            }
        }
    }

    @Test
    void boltStorageFailureReportsUncertaintyAndRecoveryInspectsTheActualEffect(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path data) throws Exception {
        for (String database : new String[] {"neo4j", "system"}) {
            var store = data.resolve(database);
            var trace = new TraceControl();
            try (var fixture = new Fixture(trace, org.dozerdb.security.AuthorizationLifecycle.NONE, store, true);
                    var session = fixture.admin.session(SessionConfig.forDatabase(database))) {
                var pooled = fixture.login();
                try (var warm = fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, pooled)) {
                    warm.commit();
                }
                trace.arm(database, "AFTER_APPLY", () -> {
                    throw new IllegalStateException("Injected failure after store application before commit return");
                });
                var failure = assertThrows(org.neo4j.driver.exceptions.Neo4jException.class, () -> session.run(
                                database.equals("system") ? "CREATE ROLE uncertain_role" : "CREATE ()")
                        .consume());
                assertTrue(failure.getMessage().contains("UNCERTAIN"), failure.getMessage());
                if (database.equals("system")) {
                    var refused = assertThrows(RuntimeException.class, () -> fixture.api("neo4j")
                            .beginTransaction(KernelTransaction.Type.EXPLICIT, pooled)
                            .close());
                    assertTrue(transientRefusal(refused), () -> stackTrace(refused));
                    assertThrows(Exception.class, fixture::login);
                    assertThrows(
                            RuntimeException.class, () -> fixture.policy("CREATE ROLE unavailable_until_recovery"));
                }
            }
            try (var recovered = new Fixture(
                            new TraceControl(), org.dozerdb.security.AuthorizationLifecycle.NONE, store, false);
                    var system = recovered.admin.session(SessionConfig.forDatabase("system"))) {
                assertEquals(database.equals("neo4j") ? 1 : 0, recovered.nodeCount());
                assertEquals(
                        database.equals("system") ? 1 : 0,
                        system.run("SHOW ROLES YIELD role WHERE role = 'uncertain_role' RETURN count(*) AS n")
                                .single()
                                .get("n")
                                .asLong());
                recovered.policy("CREATE ROLE after_uncertain_recovery");
            }
        }
    }

    /**
     * With Neo4j's out-of-disk-space protection on, a commit preallocates store space before anything is appended
     * to the transaction log, and a failure there fails that one commit: nothing was written. Such a commit is
     * reported as having had no effect, also when it is a policy change: the change is given up, everyone else
     * is admitted at once, and the same statement succeeds when it is sent again.
     */
    @Test
    void aCommitThatFailsBeforeTheLogAppendFailsAloneAndCanBeRetried() throws Exception {
        record Refused(String database, String statement, java.io.IOException cause, String code) {}
        var trace = new TraceControl();
        trace.preallocation = true;
        try (var fixture = new Fixture(trace)) {
            fixture.policy("CREATE USER bystander SET PASSWORD '" + PASSWORD + "' CHANGE NOT REQUIRED");
            var pooled = fixture.login("bystander");
            try (var warm = fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, pooled)) {
                warm.commit();
            }
            for (var refused : new Refused[] {
                new Refused(
                        "system",
                        "CREATE ROLE out_of_disk_role",
                        new org.neo4j.io.pagecache.OutOfDiskSpaceException("Injected: no space left for the stores"),
                        "Neo.DatabaseError.General.UnknownError"),
                new Refused(
                        "system",
                        "CREATE ROLE failed_allocation_role",
                        new java.io.IOException("Injected: preallocation failed"),
                        "Neo.DatabaseError.Transaction.TransactionCommitFailed"),
                new Refused(
                        "neo4j",
                        "CREATE ()",
                        new org.neo4j.io.pagecache.OutOfDiskSpaceException("Injected: no space left for the stores"),
                        "Neo.DatabaseError.General.UnknownError")
            }) {
                long nodes = fixture.nodeCount();
                long roles = roleCount(fixture);
                trace.armForUser(
                        refused.database(),
                        "PREALLOCATE",
                        "neo4j",
                        () -> TraceControl.<RuntimeException>raise(refused.cause()));
                try (var session = fixture.admin.session(SessionConfig.forDatabase(refused.database()))) {
                    var failure = assertThrows(
                            org.neo4j.driver.exceptions.Neo4jException.class,
                            () -> session.run(refused.statement()).consume(),
                            refused.statement());
                    assertTrue(failure.getMessage().contains("CANCELLED_BEFORE_EFFECT"), failure.getMessage());
                    assertFalse(failure.getMessage().contains("UNCERTAIN"), failure.getMessage());
                    assertEquals(refused.code(), failure.code(), failure.getMessage());
                }
                // Nothing was appended: nobody is refused afterwards, and the statement left nothing behind.
                try (var resumed = fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, pooled)) {
                    resumed.commit();
                }
                assertNotNull(fixture.login());
                try (var bystander = GraphDatabase.driver(
                                fixture.server.boltURI(), AuthTokens.basic("bystander", PASSWORD));
                        var session = bystander.session(SessionConfig.forDatabase("neo4j"))) {
                    assertEquals(
                            1, session.run("RETURN 1 AS n").single().get("n").asLong());
                }
                assertEquals(nodes, fixture.nodeCount(), refused.statement());
                assertEquals(roles, roleCount(fixture), refused.statement());
                try (var session = fixture.admin.session(SessionConfig.forDatabase("neo4j"))) {
                    session.run("CREATE ()").consume();
                }
                assertEquals(nodes + 1, fixture.nodeCount());
                // The same statement, sent again, takes effect once.
                try (var session = fixture.admin.session(SessionConfig.forDatabase(refused.database()))) {
                    session.run(refused.statement()).consume();
                }
                assertEquals(nodes + (refused.database().equals("neo4j") ? 2 : 1), fixture.nodeCount());
                assertEquals(roles + (refused.database().equals("system") ? 1 : 0), roleCount(fixture));
            }
        }
    }

    /**
     * The control of the test above: once the append to the transaction log has begun, a failure leaves what the
     * log holds unknown. A policy change that fails there is not given up: everyone is refused until a restart
     * has read the policy that was actually stored.
     */
    @Test
    void aPolicyChangeThatFailsOnceTheLogAppendBeganClosesAdmissionUntilRestart(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path data) throws Exception {
        var trace = new TraceControl();
        trace.preallocation = true;
        try (var fixture = new Fixture(trace, org.dozerdb.security.AuthorizationLifecycle.NONE, data, true);
                var session = fixture.admin.session(SessionConfig.forDatabase("system"))) {
            trace.arm("system", "BEFORE_LOG", () -> {
                throw new IllegalStateException("Injected failure of the log append");
            });
            var failure = assertThrows(
                    org.neo4j.driver.exceptions.Neo4jException.class,
                    () -> session.run("CREATE ROLE unappended_role").consume());
            assertTrue(failure.getMessage().contains("UNCERTAIN"), failure.getMessage());
            assertThrows(Exception.class, fixture::login);
            assertThrows(RuntimeException.class, () -> fixture.policy("CREATE ROLE unavailable_until_recovery"));
            assertThrows(RuntimeException.class, fixture::nodeCount);
        }
        try (var recovered =
                new Fixture(new TraceControl(), org.dozerdb.security.AuthorizationLifecycle.NONE, data, false)) {
            assertNotNull(recovered.login());
            try (var system = recovered.admin.session(SessionConfig.forDatabase("system"))) {
                assertEquals(
                        0,
                        system.run("SHOW ROLES YIELD role WHERE role = 'unappended_role' RETURN count(*) AS n")
                                .single()
                                .get("n")
                                .asLong());
            }
            recovered.policy("CREATE ROLE after_append_failure");
        }
    }

    private static long roleCount(Fixture fixture) {
        try (var system = fixture.admin.session(SessionConfig.forDatabase("system"))) {
            return system.run("SHOW ROLES YIELD role RETURN count(*) AS n")
                    .single()
                    .get("n")
                    .asLong();
        }
    }

    @Test
    void boltRefusalBeforeFinalPermissionReportsCancellationAndLeavesNoGraphEffect() throws Exception {
        var armed = new java.util.concurrent.atomic.AtomicBoolean();
        var captured = new java.util.concurrent.atomic.AtomicReference<Fixture>();
        var observer = new org.dozerdb.security.AuthorizationLifecycle() {
            public void initialized(org.dozerdb.security.AuthorizationLease lease) {}

            public void beforeCommitPermission(org.dozerdb.security.AuthorizationLease lease) {
                if (armed.compareAndSet(true, false)) captured.get().policy(reaching("bolt_revocation"));
            }
        };
        try (var fixture = new Fixture(new TraceControl(), observer);
                var graph = fixture.admin.session(SessionConfig.forDatabase("neo4j"))) {
            captured.set(fixture);
            armed.set(true);
            var failure = assertThrows(org.neo4j.driver.exceptions.Neo4jException.class, () -> graph.run("CREATE ()")
                    .consume());
            assertTrue(failure.getMessage().contains("CANCELLED_BEFORE_EFFECT"), failure.getMessage());
            assertEquals(0, fixture.nodeCount());
        }
    }

    /**
     * A commit reads the host's termination mark once, when it starts. A policy change that ends the lease after
     * that reading meets the commit at its final permission instead, whether or not the host has been told yet.
     * The client is answered as if the termination had come first.
     */
    @Test
    void aCommitPastItsTerminationCheckWhenAPolicyChangeEndsItReportsAuthorizationExpired() throws Exception {
        var armed = new java.util.concurrent.atomic.AtomicBoolean();
        var captured = new java.util.concurrent.atomic.AtomicReference<Fixture>();
        var observer = new org.dozerdb.security.AuthorizationLifecycle() {
            public void initialized(org.dozerdb.security.AuthorizationLease lease) {}

            public void beforeCommitPermission(org.dozerdb.security.AuthorizationLease lease) {
                if (armed.compareAndSet(true, false)) captured.get().policy(reaching("publication_status"));
            }
        };
        try (var fixture = new Fixture(new TraceControl(), observer);
                var graph = fixture.admin.session(SessionConfig.forDatabase("neo4j"))) {
            captured.set(fixture);
            var transaction = graph.beginTransaction();
            transaction.run("CREATE ()").consume();
            armed.set(true);
            var failure = assertThrows(org.neo4j.driver.exceptions.Neo4jException.class, transaction::commit);
            transaction.close();
            assertFalse(armed.get(), "The policy change must have been published inside the commit");
            assertEquals("Neo.ClientError.Security.AuthorizationExpired", failure.code(), failure.getMessage());
            assertTrue(failure.getMessage().contains("CANCELLED_BEFORE_EFFECT"), failure.getMessage());
            assertEquals(0, fixture.nodeCount());
        }
    }

    /**
     * A commit listener of the host reads for the committing transaction after a policy change ended its
     * authorization and before the host's termination signal. The authorization refuses the read as unauthorized;
     * the host hands that refusal through rollback and reset, and the client's commit is answered as the
     * terminated transaction it is.
     */
    @Test
    void aCommitWhoseListenerReadsAfterAPolicyChangeEndedItReportsAuthorizationExpired() throws Exception {
        var armed = new java.util.concurrent.atomic.AtomicBoolean();
        var beforeSignal = new Barrier();
        var observer = new org.dozerdb.security.AuthorizationLifecycle() {
            public void initialized(org.dozerdb.security.AuthorizationLease lease) {}

            public void beforePolicyTerminationSignal(org.dozerdb.security.AuthorizationLease lease) {
                if (armed.compareAndSet(true, false)) beforeSignal.pause();
            }
        };
        var listening = new java.util.concurrent.atomic.AtomicBoolean();
        var read = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        var change = new java.util.concurrent.atomic.AtomicReference<Thread>();
        try (var fixture = new Fixture(new TraceControl(), observer);
                var graph = fixture.admin.session(SessionConfig.forDatabase("neo4j"))) {
            fixture.server
                    .databaseManagementService()
                    .registerTransactionEventListener(
                            "neo4j", new org.neo4j.graphdb.event.TransactionEventListenerAdapter<Void>() {
                                @Override
                                public Void beforeCommit(
                                        org.neo4j.graphdb.event.TransactionData data,
                                        org.neo4j.graphdb.Transaction transaction,
                                        org.neo4j.graphdb.GraphDatabaseService database)
                                        throws Exception {
                                    if (!listening.compareAndSet(true, false)) return null;
                                    var publishing = new Thread(() -> fixture.policy(reaching("listener_read")));
                                    change.set(publishing);
                                    armed.set(true);
                                    publishing.start();
                                    try {
                                        beforeSignal.awaitEntry();
                                        ((org.neo4j.kernel.impl.coreapi.InternalTransaction) transaction)
                                                .securityContext()
                                                .mode();
                                    } catch (Throwable refused) {
                                        read.set(refused);
                                        throw refused;
                                    } finally {
                                        beforeSignal.release.countDown();
                                    }
                                    return null;
                                }
                            });
            var transaction = graph.beginTransaction();
            transaction.run("CREATE ()").consume();
            listening.set(true);
            var failure = assertThrows(org.neo4j.driver.exceptions.Neo4jException.class, transaction::commit);
            transaction.close();
            assertNotNull(change.get(), "The listener must have run inside the commit");
            change.get().join(WaitLimit.MILLIS);
            assertFalse(change.get().isAlive(), "The policy change must return after its signal");
            // The read met the lease, not the host's termination mark: the status below comes from its refusal.
            var refusal = assertInstanceOf(
                    org.neo4j.graphdb.security.AuthorizationViolationException.class,
                    read.get(),
                    "The listener's read must be refused by the authorization before the host signal");
            assertEquals(org.neo4j.kernel.api.exceptions.Status.Security.Unauthorized, refusal.status());
            assertEquals("Neo.ClientError.Security.AuthorizationExpired", failure.code(), failure.getMessage());
            assertTrue(failure.getMessage().contains("CANCELLED_BEFORE_EFFECT"), failure.getMessage());
            assertEquals(0, fixture.nodeCount());
        }
    }

    /**
     * Between a publication's end of a lease and the host's termination signal, a commit refused at its final
     * permission and one refused in a commit listener's read are both answered as authorization-expired, and a
     * refusal that carries no cause of this admission stays unauthorized.
     */
    @Test
    void publicationRefusalsKeepTheirCauseBeforeTheHostReceivesItsSignal() throws Exception {
        try (var fixture = new Fixture();
                var graph = fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, fixture.login())) {
            var parent = (org.dozerdb.security.LeasedSecurityContext) graph.securityContext();
            var database = parent.lease().databaseId();
            long sequence = parent.lease().transactionSequence() + 1;
            var inspect = new java.util.concurrent.atomic.AtomicReference<Runnable>();
            var registered = (org.dozerdb.security.LeasedSecurityContext) parent.forTransaction(
                    database, sequence, () -> inspect.get().run(), Long.MAX_VALUE, System::nanoTime);
            // This lease reads the same published revision without a registry visit to record it.
            var reader = parent.forTransaction(database, sequence + 1, () -> {}, Long.MAX_VALUE, System::nanoTime);
            var readerLease = ((org.dozerdb.security.LeasedSecurityContext) reader).lease();
            var hostSignalled = new java.util.concurrent.atomic.AtomicBoolean();
            record Refusals(RuntimeException permission, RuntimeException listener, RuntimeException unrelated) {}
            var results = new java.util.concurrent.atomic.AtomicReference<Refusals>();
            inspect.set(() -> {
                var permission = assertThrows(
                        RuntimeException.class, () -> registered.lease().acquireCommitPermit(true));
                var read = assertThrows(org.neo4j.graphdb.security.AuthorizationViolationException.class, reader::mode);
                assertEquals(org.neo4j.kernel.api.exceptions.Status.Security.Unauthorized, read.status());
                readerLease.retire();
                // Community preserves a beforeCommit listener's refusal across rollback and reset.
                var listener = new org.neo4j.internal.kernel.api.exceptions.TransactionFailureException(
                        read.status(), read, read.getMessage());
                var unrelated =
                        org.neo4j.graphdb.security.AuthorizationViolationException.permissionDeniedUnauthorized();
                results.set(new Refusals(
                        registered.lease().commitFailure(permission),
                        readerLease.commitFailure(listener),
                        registered.lease().commitFailure(unrelated)));
                registered.lease().cancelForPolicyPublication(sequence, () -> hostSignalled.compareAndSet(false, true));
            });
            registered.lease().register();
            try {
                fixture.policy(reaching("before_host_signal"));
                assertTrue(hostSignalled.get(), "The sequence-bound host signal must follow the three commit results");
                var failures = results.get();
                assertAll(
                        () -> assertBeforeEffectStatus(
                                failures.permission(),
                                org.neo4j.kernel.api.exceptions.Status.Security.AuthorizationExpired),
                        () -> assertBeforeEffectStatus(
                                failures.listener(),
                                org.neo4j.kernel.api.exceptions.Status.Security.AuthorizationExpired),
                        () -> assertBeforeEffectStatus(
                                failures.unrelated(), org.neo4j.kernel.api.exceptions.Status.Security.Unauthorized));
            } finally {
                registered.lease().retire();
                readerLease.retire();
            }
        }
    }

    /** A lease of {@code admitted}'s admission that is not registered: no publication visits it. */
    private static org.dozerdb.security.AuthorizationLease unregistered(
            org.dozerdb.security.LeasedSecurityContext admitted, long sequence) {
        var derived = admitted.forTransaction(
                admitted.lease().databaseId(), sequence, () -> {}, Long.MAX_VALUE, System::nanoTime);
        return ((org.dozerdb.security.LeasedSecurityContext) derived).lease();
    }

    /**
     * The host's signal ends a lease that nothing ended yet, as a parent's termination does to its child. The
     * signal is no evidence of its cause: a publication also signals a lease that a withdrawn key ended earlier.
     * A commit refused after it is answered as authorization-expired only if a published change reached the
     * lease.
     */
    @Test
    void aHostSignalEndsALeaseForAPolicyChangeOnlyIfAPublishedOneReachedIt() throws Exception {
        try (var fixture = new Fixture();
                var graph = fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, fixture.login())) {
            var parent = (org.dozerdb.security.LeasedSecurityContext) graph.securityContext();
            long sequence = parent.lease().transactionSequence() + 1;
            var unreached = unregistered(parent, sequence);
            var reached = unregistered(parent, sequence + 1);
            try {
                assertTrue(unreached.cancelForPolicyPublication(sequence, () -> true));
                var withoutChange = assertThrows(RuntimeException.class, () -> unreached.acquireCommitPermit(true));
                fixture.policy(reaching("before_child_signal"));
                // The publication did not visit this lease, and the lease has made no check of its own.
                assertTrue(reached.cancelForPolicyPublication(sequence + 1, () -> true));
                var afterChange = assertThrows(RuntimeException.class, () -> reached.acquireCommitPermit(true));
                assertAll(
                        () -> assertBeforeEffectStatus(
                                unreached.commitFailure(withoutChange),
                                org.neo4j.kernel.api.exceptions.Status.Security.Unauthorized),
                        () -> assertBeforeEffectStatus(
                                reached.commitFailure(afterChange),
                                org.neo4j.kernel.api.exceptions.Status.Security.AuthorizationExpired),
                        // The security log's reason for both is the one of an ended authorization.
                        () -> assertEquals(
                                org.dozerdb.security.AuthorizationLease.AUTHORIZATION_ENDED, unreached.endReason()),
                        () -> assertEquals(
                                org.dozerdb.security.AuthorizationLease.AUTHORIZATION_ENDED, reached.endReason()));
            } finally {
                unreached.retire();
                reached.retire();
            }
        }
    }

    /**
     * A refusal names the admission whose authority ended. Carried into the commit of another admission, as a
     * commit listener that works for someone else can do, it is not the end of that one.
     */
    @Test
    void aRefusalIssuedForAnotherAdmissionIsNotThisCommitsEnd() throws Exception {
        try (var fixture = new Fixture();
                var first = fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, fixture.login());
                var second = fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, fixture.login())) {
            var one = (org.dozerdb.security.LeasedSecurityContext) first.securityContext();
            var two = (org.dozerdb.security.LeasedSecurityContext) second.securityContext();
            assertNotEquals(one.lease().origin().id(), two.lease().origin().id());
            long sequence =
                    Math.max(one.lease().transactionSequence(), two.lease().transactionSequence()) + 1;
            var reader =
                    one.forTransaction(one.lease().databaseId(), sequence, () -> {}, Long.MAX_VALUE, System::nanoTime);
            var own = ((org.dozerdb.security.LeasedSecurityContext) reader).lease();
            var other = unregistered(two, sequence + 1);
            try {
                fixture.policy(reaching("another_admission"));
                var read = assertThrows(org.neo4j.graphdb.security.AuthorizationViolationException.class, reader::mode);
                var listener = new org.neo4j.internal.kernel.api.exceptions.TransactionFailureException(
                        read.status(), read, read.getMessage());
                assertAll(
                        () -> assertBeforeEffectStatus(
                                own.commitFailure(listener),
                                org.neo4j.kernel.api.exceptions.Status.Security.AuthorizationExpired),
                        () -> assertBeforeEffectStatus(
                                other.commitFailure(listener),
                                org.neo4j.kernel.api.exceptions.Status.Security.Unauthorized),
                        () -> assertEquals(
                                org.dozerdb.security.AuthorizationLease.AUTHORIZATION_ENDED, own.endReason()));
            } finally {
                own.retire();
                other.retire();
            }
        }
    }

    /**
     * A statement that did not start is answered as its terminated transaction only by the refusal of a policy
     * change that ended its own admission. The refusal of another admission, of a lease that a signal ended
     * without a published change, and a failure that is no refusal are handed back as they are.
     */
    @Test
    void aStatementRefusalIsAnsweredAsTerminatedOnlyForItsOwnAdmissionsPolicyChange() throws Exception {
        try (var fixture = new Fixture();
                var first = fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, fixture.login());
                var second = fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, fixture.login())) {
            var one = (org.dozerdb.security.LeasedSecurityContext) first.securityContext();
            var two = (org.dozerdb.security.LeasedSecurityContext) second.securityContext();
            long sequence =
                    Math.max(one.lease().transactionSequence(), two.lease().transactionSequence()) + 1;
            var signalled = unregistered(one, sequence);
            var own = unregistered(one, sequence + 1);
            var other = unregistered(two, sequence + 2);
            try {
                assertTrue(signalled.cancelForPolicyPublication(sequence, () -> true));
                var withoutChange = assertThrows(
                        org.neo4j.graphdb.security.AuthorizationViolationException.class, signalled::assertValid);
                fixture.policy(reaching("statement_refusal"));
                var ended = assertThrows(
                        org.neo4j.graphdb.security.AuthorizationViolationException.class, own::assertValid);
                assertEquals(org.neo4j.kernel.api.exceptions.Status.Security.Unauthorized, ended.status());
                var unrelated = new IllegalStateException("not a refusal");
                var terminated = assertInstanceOf(
                        org.neo4j.graphdb.TransactionTerminatedException.class, own.statementFailure(ended));
                assertAll(
                        () -> assertEquals(
                                org.neo4j.kernel.api.exceptions.Status.Security.AuthorizationExpired,
                                terminated.status()),
                        () -> assertSame(ended, other.statementFailure(ended)),
                        () -> assertSame(withoutChange, signalled.statementFailure(withoutChange)),
                        // The published change reached this lease afterwards; the earlier refusal is not its end.
                        () -> assertSame(withoutChange, own.statementFailure(withoutChange)),
                        () -> assertSame(unrelated, own.statementFailure(unrelated)));
            } finally {
                signalled.retire();
                own.retire();
                other.retire();
            }
        }
    }

    /**
     * A policy change committed within a transaction's own admission ends that admission's leases without a
     * signal. Their commits are never answered as cancelled before any effect, whichever check refuses them: the
     * change is a committed effect of the admission, recorded before it is published.
     */
    @Test
    void aCommitEndedByItsOwnAdmissionsPolicyChangeReportsThatChangeAsAnEffect() throws Exception {
        try (var fixture = new Fixture();
                var parent = fixture.api("system").beginTransaction(KernelTransaction.Type.EXPLICIT, fixture.login())) {
            var admitted = (org.dozerdb.security.LeasedSecurityContext) parent.securityContext();
            var lease = admitted.lease();
            var reader = admitted.forTransaction(
                    lease.databaseId(), lease.transactionSequence() + 1, () -> {}, Long.MAX_VALUE, System::nanoTime);
            var sibling = ((org.dozerdb.security.LeasedSecurityContext) reader).lease();
            try {
                try (var child = fixture.api("system")
                        .beginTransaction(KernelTransaction.Type.EXPLICIT, parent.securityContext())) {
                    child.execute(reaching("own_admission")).close();
                    child.commit();
                }
                assertFalse(parent.kernelTransaction().isTerminated(), "Its own change does not signal the admission");
                // The registered lease was visited by the publication; the other one reads the revision itself.
                var permission = assertThrows(RuntimeException.class, () -> lease.acquireCommitPermit(true));
                var read = assertThrows(org.neo4j.graphdb.security.AuthorizationViolationException.class, reader::mode);
                var listener = new org.neo4j.internal.kernel.api.exceptions.TransactionFailureException(
                        read.status(), read, read.getMessage());
                for (var result : java.util.List.of(lease.commitFailure(permission), sibling.commitFailure(listener))) {
                    var failure = assertInstanceOf(org.neo4j.graphdb.TransactionFailureException.class, result);
                    assertEquals(
                            org.neo4j.kernel.api.exceptions.Status.Transaction.TransactionCommitFailed,
                            failure.status(),
                            failure.getMessage());
                    assertTrue(failure.getMessage().contains("COMMITTED_BUT_UNACKNOWLEDGED"), failure.getMessage());
                }
            } finally {
                sibling.retire();
            }
        }
    }

    private static void assertBeforeEffectStatus(
            RuntimeException result, org.neo4j.kernel.api.exceptions.Status expected) {
        var failure = assertInstanceOf(org.neo4j.graphdb.TransactionFailureException.class, result);
        assertEquals(expected, failure.status(), failure.getMessage());
        assertTrue(failure.getMessage().contains("CANCELLED_BEFORE_EFFECT"), failure.getMessage());
    }

    @Test
    void forcedExitAcrossPermissionPrepareAndPublicationRecoversActualPolicyAndEvidence(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path home) throws Exception {
        for (String phase : new String[] {"before-permission", "before-log", "after-log", "after-apply"}) {
            var data = home.resolve(phase).resolve("data");
            var marker = home.resolve(phase + ".marker");
            var output = home.resolve(phase + ".log");
            var child = new ProcessBuilder(WaitLimit.childJvm(
                            "-Xmx256m",
                            "--add-opens=java.base/java.nio=ALL-UNNAMED",
                            "-cp",
                            System.getProperty("java.class.path"),
                            CrashProcess.class.getName(),
                            data.toString(),
                            marker.toString(),
                            phase))
                    .redirectErrorStream(true)
                    .redirectOutput(output.toFile())
                    .start();
            try {
                assertTrue(
                        child.waitFor(3 * WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS),
                        "Crash barrier not reached: " + output);
                assertEquals(71, child.exitValue(), java.nio.file.Files.readString(output));
                assertEquals(phase, java.nio.file.Files.readString(marker));
            } finally {
                if (child.isAlive()) {
                    child.destroyForcibly();
                    child.waitFor();
                }
            }
            boolean committed = phase.startsWith("after-");
            try (var recovered = new Fixture(
                            new TraceControl(), org.dozerdb.security.AuthorizationLifecycle.NONE, data, false);
                    var system = recovered.admin.session(SessionConfig.forDatabase("system"))) {
                assertEquals(
                        committed ? 1 : 0,
                        system.run("SHOW ROLES YIELD role WHERE role = 'crash_role' RETURN count(*) AS n")
                                .single()
                                .get("n")
                                .asLong(),
                        phase);
                recovered.policy("CREATE ROLE recovered_publication");
                assertEquals(0, recovered.nodeCount());
            }
        }
    }

    /** Abrupt exit at actual permission, prepared-log or applied-store boundaries; no shutdown checkpoint. */
    public static final class CrashProcess {
        public static void main(String[] arguments) throws Exception {
            var data = java.nio.file.Path.of(arguments[0]);
            var marker = java.nio.file.Path.of(arguments[1]);
            String phase = arguments[2];
            var trace = new TraceControl();
            var armed = new java.util.concurrent.atomic.AtomicBoolean();
            Runnable crash = () -> {
                try {
                    java.nio.file.Files.writeString(marker, phase);
                } catch (java.io.IOException failure) {
                    throw new java.io.UncheckedIOException(failure);
                }
                Runtime.getRuntime().halt(71);
            };
            var observer = new org.dozerdb.security.AuthorizationLifecycle() {
                public void initialized(org.dozerdb.security.AuthorizationLease lease) {}

                public void beforeCommitPermission(org.dozerdb.security.AuthorizationLease lease) {
                    if (phase.equals("before-permission") && armed.compareAndSet(true, false)) crash.run();
                }
            };
            try (var fixture = new Fixture(trace, observer, data, true);
                    var mutation =
                            fixture.api("system").beginTransaction(KernelTransaction.Type.EXPLICIT, fixture.login())) {
                mutation.execute("CREATE ROLE crash_role").close();
                armed.set(true);
                if (phase.equals("before-log")) trace.armForCurrentThread("system", "BEFORE_LOG", crash);
                if (phase.equals("after-log")) trace.armForCurrentThread("system", "AFTER_LOG", crash);
                if (phase.equals("after-apply")) trace.armForCurrentThread("system", "AFTER_APPLY", crash);
                mutation.kernelTransaction().commit(KernelTransaction.NO_MONITOR);
                throw new AssertionError("Commit returned without reaching the crash barrier");
            }
        }
    }

    @Test
    void publicationBeforeFinalPermissionRefusesEveryCommitFamily() throws Exception {
        orderedCommitFamilies(false);
    }

    @Test
    void finalPermissionBeforePublicationAllowsEveryAlreadyPermittedCommitFamily() throws Exception {
        orderedCommitFamilies(true);
    }

    private static void orderedCommitFamilies(boolean permissionFirst) throws Exception {
        var active = new java.util.concurrent.atomic.AtomicReference<Barrier>();
        var observer = new org.dozerdb.security.AuthorizationLifecycle() {
            public void initialized(org.dozerdb.security.AuthorizationLease lease) {}

            private void pause() {
                var barrier = active.getAndSet(null);
                if (barrier != null) barrier.pause();
            }

            public void beforeCommitPermission(org.dozerdb.security.AuthorizationLease lease) {
                if (!permissionFirst) pause();
            }

            public void commitPermitted(org.dozerdb.security.AuthorizationLease lease) {
                if (permissionFirst) pause();
            }
        };
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try (var fixture = new Fixture(new TraceControl(), observer)) {
            for (String family : new String[] {"readOnly", "reverted", "data", "schema", "token"}) {
                var login = fixture.login();
                var barrier = new Barrier();
                var result = executor.submit(() -> {
                    try (var transaction =
                            fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, login)) {
                        switch (family) {
                            case "reverted" -> transaction.createNode().delete();
                            case "data" -> transaction.createNode();
                            case "schema" -> transaction
                                    .schema()
                                    .indexFor(org.neo4j.graphdb.Label.label("OrderedSchema"))
                                    .on("value")
                                    .withName("ordered_schema")
                                    .create();
                            case "token" -> transaction
                                    .kernelTransaction()
                                    .tokenWrite()
                                    .labelCreateForName("OrderedToken", false);
                            default -> {}
                        }
                        active.set(barrier);
                        if (permissionFirst) transaction.commit();
                        else {
                            var failure = assertThrows(
                                    RuntimeException.class,
                                    () -> transaction.kernelTransaction().commit(KernelTransaction.NO_MONITOR));
                            assertTrue(
                                    failure.getMessage()
                                            .contains(
                                                    family.equals("schema")
                                                            ? "COMMITTED_BUT_UNACKNOWLEDGED"
                                                            : "CANCELLED_BEFORE_EFFECT"),
                                    failure.getMessage());
                        }
                    }
                    return null;
                });
                try {
                    barrier.awaitEntry();
                    fixture.policy(reaching("ordered_" + family.toLowerCase()));
                } finally {
                    barrier.release.countDown();
                }
                result.get(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS);
            }
            assertEquals(permissionFirst ? 1 : 0, fixture.nodeCount());
            try (var fresh = fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, fixture.login())) {
                assertEquals(
                        permissionFirst ? 1 : 0,
                        java.util.stream.StreamSupport.stream(
                                        fresh.schema().getIndexes().spliterator(), false)
                                .filter(index -> index.getName().equals("ordered_schema"))
                                .count());
                assertEquals(
                        permissionFirst, fresh.kernelTransaction().tokenRead().nodeLabel("OrderedToken") >= 0);
            }
        } finally {
            var remaining = active.getAndSet(null);
            if (remaining != null) remaining.release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    /**
     * Both admissions have already selected the authority of the user about to lose editor. Resume one while
     * the writer holds its reservation and the other after the writer reports failure. No driver retries.
     */
    @org.junit.jupiter.params.ParameterizedTest(name = "{0} across {1}")
    @org.junit.jupiter.params.provider.CsvSource({"hit,rollback", "fill,rollback", "hit,uncertain", "fill,uncertain"})
    void admissionAcrossFailedPublication(String path, String outcome) throws Exception {
        boolean hit = path.equals("hit");
        boolean uncertain = outcome.equals("uncertain");
        var trace = new TraceControl();
        trace.preallocation = !uncertain;
        var during = new Barrier();
        var after = new Barrier();
        var reserved = new Barrier();
        var next = new java.util.concurrent.atomic.AtomicReference<Barrier>();
        var observer = new AuthorizationConcurrencyIntegrationTest.Reads("pooled") {
            private void pause(String name) {
                if (!name.equals("pooled")) return;
                var gate = next.getAndSet(null);
                if (gate != null) gate.pause();
            }

            @Override
            public void nativeAuthorityLoaded(String name) {
                if (!hit) pause(name);
            }

            @Override
            public void initializing(org.dozerdb.security.AuthorizationLease lease) {
                if (hit) pause(lease.origin().executingUser());
            }
        };
        var executor = java.util.concurrent.Executors.newFixedThreadPool(3);
        try (var fixture = new Fixture(trace, observer)) {
            fixture.policy("CREATE USER pooled SET PASSWORD '" + PASSWORD + "' CHANGE NOT REQUIRED");
            fixture.policy("GRANT ROLE editor TO pooled");
            var api = fixture.api("neo4j");
            var first = fixture.login("pooled");
            var second = fixture.login("pooled");
            try (var warm = api.beginTransaction(KernelTransaction.Type.EXPLICIT, first)) {
                warm.commit();
            }
            if (!hit) fixture.policy("GRANT ROLE reader TO pooled");
            observer.count.set(0);
            try {
                next.set(during);
                var pending = executor.submit(() -> api.beginTransaction(KernelTransaction.Type.EXPLICIT, first)
                        .close());
                during.awaitEntry();
                next.set(after);
                var delayed = executor.submit(() -> api.beginTransaction(KernelTransaction.Type.EXPLICIT, second)
                        .close());
                after.awaitEntry();
                assertEquals(hit ? 0 : 2, observer.count.get());

                if (uncertain) {
                    trace.arm("system", "AFTER_APPLY", () -> {
                        reserved.pause();
                        throw new IllegalStateException("Injected failure after applying role revocation");
                    });
                } else {
                    trace.armForUser("system", "PREALLOCATE", "neo4j", () -> {
                        reserved.pause();
                        TraceControl.<RuntimeException>raise(new java.io.IOException("Injected failure before append"));
                    });
                }
                var writer = executor.submit(() -> assertThrows(
                        org.neo4j.driver.exceptions.Neo4jException.class,
                        () -> fixture.policy("REVOKE ROLE editor FROM pooled")));
                reserved.awaitEntry();
                during.release.countDown();
                assertRetryableAdmission(pending);
                assertFalse(writer.isDone());
                reserved.release.countDown();
                var failure = writer.get(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS);
                assertTrue(
                        failure.getMessage().contains(uncertain ? "UNCERTAIN" : "CANCELLED_BEFORE_EFFECT"),
                        failure::getMessage);

                after.release.countDown();
                if (uncertain) {
                    assertRetryableAdmission(delayed);
                    assertRetryableAdmission(
                            executor.submit(() -> api.beginTransaction(KernelTransaction.Type.EXPLICIT, first)
                                    .close()));
                } else {
                    delayed.get(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS);
                    try (var resumed = api.beginTransaction(KernelTransaction.Type.EXPLICIT, first)) {
                        resumed.createNode();
                        resumed.commit();
                    }
                    assertEquals(1, fixture.nodeCount());
                }
            } finally {
                during.release.countDown();
                after.release.countDown();
                reserved.release.countDown();
            }
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    private static void assertRetryableAdmission(java.util.concurrent.Future<?> work) {
        var failure = assertThrows(
                java.util.concurrent.ExecutionException.class,
                () -> work.get(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS));
        assertTrue(transientRefusal(failure.getCause()), () -> stackTrace(failure.getCause()));
    }

    @Test
    void callbackReentryAndFailureBeforeFinalPermissionReleaseThePublicationReservation() throws Exception {
        var armed = new java.util.concurrent.atomic.AtomicBoolean();
        var captured = new java.util.concurrent.atomic.AtomicReference<Fixture>();
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        var observer = new org.dozerdb.security.AuthorizationLifecycle() {
            public void initialized(org.dozerdb.security.AuthorizationLease lease) {}

            public void beforeCommitPermission(org.dozerdb.security.AuthorizationLease lease) {
                if (!armed.compareAndSet(true, false)) return;
                try {
                    // The pending change concerns no user: the administrator logs in again without waiting for it.
                    executor.submit(() -> captured.get().login())
                            .get(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS);
                } catch (Exception failure) {
                    throw new AssertionError(
                            "Reentry was refused or waited for coordinator or policy storage", failure);
                }
                throw new IllegalStateException("Injected pre-permit publication failure");
            }
        };
        try (var fixture = new Fixture(new TraceControl(), observer)) {
            captured.set(fixture);
            armed.set(true);
            var failure = assertThrows(RuntimeException.class, () -> fixture.policy("CREATE ROLE rolled_back_role"));
            assertTrue(failure.getMessage().contains("CANCELLED_BEFORE_EFFECT"), failure.getMessage());
            try (var system = fixture.admin.session(SessionConfig.forDatabase("system"))) {
                assertEquals(
                        0,
                        system.run("SHOW ROLES YIELD role WHERE role = 'rolled_back_role' RETURN count(*) AS n")
                                .single()
                                .get("n")
                                .asLong());
            }
            fixture.policy("CREATE ROLE after_failed_publication");
            assertEquals(0, fixture.nodeCount());
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    @Test
    void failureAfterApplyIsUncertainEvenWhenIndependentInspectionFindsTheCommit() throws Exception {
        var trace = new TraceControl();
        try (var fixture = new Fixture(trace)) {
            try (var transaction =
                    fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, fixture.login())) {
                transaction.createNode();
                trace.armForCurrentThread("neo4j", "AFTER_APPLY", () -> {
                    throw new IllegalStateException("Injected after-apply failure");
                });
                var failure = assertThrows(
                        RuntimeException.class,
                        () -> transaction.kernelTransaction().commit(KernelTransaction.NO_MONITOR));
                assertTrue(failure.getMessage().contains("UNCERTAIN"), failure.getMessage());
            }
            assertEquals(1, fixture.nodeCount());
        }
    }

    @Test
    void readOnlyAndRevertedCommitsHaveLogicalReceiptsWithoutClaimingChangedDurableState() throws Exception {
        try (var fixture = new Fixture()) {
            for (boolean reverted : new boolean[] {false, true}) {
                try (var transaction =
                        fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, fixture.login())) {
                    if (reverted) transaction.createNode().delete();
                    var failure = assertThrows(RuntimeException.class, () -> transaction
                            .kernelTransaction()
                            .commit(new KernelTransaction.KernelTransactionMonitor() {
                                public void beforeApply() {}

                                public void afterCommit(org.neo4j.internal.kernel.api.ExecutionStatistics statistics) {
                                    throw new IllegalStateException("Injected logical acknowledgment failure");
                                }
                            }));
                    assertTrue(failure.getMessage().contains("COMMITTED_BUT_UNACKNOWLEDGED"), failure.getMessage());
                    assertTrue(failure.getMessage().contains("READ_ONLY"), failure.getMessage());
                }
            }
            assertEquals(0, fixture.nodeCount());
        }
    }

    @Test
    void partialInitializationFailureDisposesEveryBorrowerAndLeavesCapacityAvailable() throws Exception {
        var control = new TraceControl();
        var captured = new java.util.concurrent.atomic.AtomicReference<org.dozerdb.security.AuthorizationLease>();
        var observer = new org.dozerdb.security.AuthorizationLifecycle() {
            public void initialized(org.dozerdb.security.AuthorizationLease lease) {}

            public void initializing(org.dozerdb.security.AuthorizationLease lease) {
                captured.set(lease);
            }
        };
        try (var fixture = new Fixture(control, observer)) {
            var login = fixture.login();
            for (int attempt = 0; attempt < 32; attempt++) {
                control.armForCurrentThread("neo4j", "INITIALIZING", () -> {
                    throw new IllegalStateException("Injected initialization failure");
                });
                var failure = assertThrows(RuntimeException.class, () -> {
                    try (var transaction =
                            fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, login)) {}
                });
                assertTrue(failure.getMessage().contains("Injected initialization failure"), failure.getMessage());
                assertNotNull(captured.get());
                assertThrows(RuntimeException.class, captured.get()::assertValid);
            }
            try (var fresh = fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, fixture.login())) {
                fresh.createNode();
                fresh.commit();
            }
            assertEquals(1, fixture.nodeCount());
        }
    }

    @Test
    void failedInitializedCallbackRetiresTheLeaseAndDisposesTheBorrower() throws Exception {
        var armed = new java.util.concurrent.atomic.AtomicBoolean();
        var captured = new java.util.concurrent.atomic.AtomicReference<org.dozerdb.security.AuthorizationLease>();
        try (var fixture = new Fixture(new TraceControl(), lease -> {
            if (armed.compareAndSet(true, false)) {
                captured.set(lease);
                throw new IllegalStateException("Injected initialized callback failure");
            }
        })) {
            var login = fixture.login();
            for (int attempt = 0; attempt < 32; attempt++) {
                armed.set(true);
                var failure = assertThrows(RuntimeException.class, () -> {
                    try (var transaction =
                            fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, login)) {}
                });
                assertTrue(
                        failure.getMessage().contains("Injected initialized callback failure"), failure.getMessage());
                assertNotNull(captured.get());
                assertThrows(RuntimeException.class, captured.get()::assertValid);
            }
            try (var fresh = fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, fixture.login())) {
                fresh.createNode();
                fresh.commit();
            }
            assertEquals(1, fixture.nodeCount());
        }
    }

    @Test
    void boltFailureAfterCommitReportsCommittedButUnacknowledgedAndRetainsTheEffect() throws Exception {
        var armed = new java.util.concurrent.atomic.AtomicBoolean(true);
        try (var fixture = new Fixture()) {
            fixture.server
                    .databaseManagementService()
                    .registerTransactionEventListener(
                            "neo4j", new org.neo4j.graphdb.event.TransactionEventListenerAdapter<Void>() {
                                @Override
                                public void afterCommit(
                                        org.neo4j.graphdb.event.TransactionData data,
                                        Void state,
                                        org.neo4j.graphdb.GraphDatabaseService database) {
                                    if (armed.compareAndSet(true, false))
                                        throw new IllegalStateException("Injected acknowledgment failure");
                                }
                            });
            try (var graph = fixture.admin.session(SessionConfig.forDatabase("neo4j"))) {
                var failure = assertThrows(org.neo4j.driver.exceptions.Neo4jException.class, () -> graph.run(
                                "CREATE (:CommittedWithoutAcknowledgment)")
                        .consume());
                assertTrue(failure.getMessage().contains("COMMITTED_BUT_UNACKNOWLEDGED"), failure.getMessage());
            }
            assertEquals(1, fixture.nodeCount());
        }
    }

    @Test
    void earlierFinalPermitCanFinishAfterPublicationWithoutDrainingTheAdministrator() throws Exception {
        var barrier = new Barrier();
        var armed = new java.util.concurrent.atomic.AtomicBoolean();
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        var observer = new org.dozerdb.security.AuthorizationLifecycle() {
            public void initialized(org.dozerdb.security.AuthorizationLease lease) {}

            public void commitPermitted(org.dozerdb.security.AuthorizationLease lease) {
                if (armed.compareAndSet(true, false)) barrier.pause();
            }
        };
        try (var fixture = new Fixture(new TraceControl(), observer)) {
            var login = fixture.login();
            var commit = executor.submit(() -> {
                try (var transaction = fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, login)) {
                    transaction.createNode();
                    armed.set(true);
                    transaction.commit();
                }
            });
            try {
                barrier.awaitEntry();
                fixture.policy(reaching("after_permit_role"));
                assertFalse(commit.isDone(), "Publication must finish while earlier commit remains paused");
            } finally {
                barrier.release.countDown();
            }
            commit.get(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(1, fixture.nodeCount());
        } finally {
            barrier.release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    @Test
    void pendingPublicationRefusesCrossDatabaseAdmissionBeforePolicyStoreReads() throws Exception {
        var control = new TraceControl();
        var barrier = new Barrier();
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try (var fixture = new Fixture(control)) {
            var login = fixture.login();
            var publication = executor.submit(() -> {
                try (var mutation = fixture.api("system").beginTransaction(KernelTransaction.Type.EXPLICIT, login)) {
                    mutation.execute(reaching("reentry_role")).close();
                    control.armForCurrentThread("system", "AFTER_LOG", barrier::pause);
                    mutation.commit();
                }
            });
            try {
                barrier.awaitEntry();
                var admission = executor.submit(() -> assertThrows(RuntimeException.class, () -> {
                    try (var transaction =
                            fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, login)) {}
                }));
                // Watchdog proves absence of a lock wait; this is not a product latency promise.
                admission.get(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS);
            } finally {
                barrier.release.countDown();
                publication.get(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS);
            }
            assertEquals(0, fixture.nodeCount());
        } finally {
            barrier.release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    @Test
    void publicationDuringCompletedInitializationRefusesAdmissionBeforeReturningATransaction() throws Exception {
        var barrier = new Barrier();
        var armed = new java.util.concurrent.atomic.AtomicBoolean();
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try (var fixture = new Fixture(new TraceControl(), lease -> {
            if (armed.compareAndSet(true, false)) barrier.pause();
        })) {
            var login = fixture.login();
            armed.set(true);
            var admission = executor.submit(() -> assertThrows(RuntimeException.class, () -> {
                try (var transaction = fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, login)) {
                    // Merely returning a transaction here violates completed-admission validation.
                }
            }));
            try {
                barrier.awaitEntry();
                fixture.policy(reaching("admission_role"));
            } finally {
                barrier.release.countDown();
            }
            admission.get(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS);
            try (var fresh = fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, fixture.login())) {
                fresh.createNode();
                fresh.commit();
            }
            assertEquals(1, fixture.nodeCount());
        } finally {
            barrier.release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    /**
     * A publication ordered between a transaction's policy read and its admission, or between its work and its
     * final commit permission, refuses that step exactly when the change reaches the transaction's user.
     */
    @org.junit.jupiter.params.ParameterizedTest(name = "{0}: {1}")
    @org.junit.jupiter.params.provider.CsvSource(
            delimiter = '|',
            value = {
                "admission|REVOKE ROLE racing FROM racer|true",
                "admission|DENY READ {secret} ON GRAPH neo4j NODES Hidden TO racing|true",
                "admission|ALTER USER racer SET STATUS SUSPENDED|true",
                "admission|GRANT ROLE elsewhere TO racer|true",
                "admission|DENY READ {secret} ON GRAPH neo4j NODES Hidden TO PUBLIC|true",
                "admission|ALTER USER bystander SET PASSWORD 'another-password-123' CHANGE NOT REQUIRED|false",
                "admission|GRANT ROLE racing TO bystander|false",
                "admission|REVOKE ROLE elsewhere FROM bystander|false",
                "admission|DENY READ {secret} ON GRAPH neo4j NODES Hidden TO elsewhere|false",
                "admission|CREATE ROLE fresh|false",
                "admission|DROP USER bystander|false",
                "commit|REVOKE ROLE racing FROM racer|true",
                "commit|DENY READ {secret} ON GRAPH neo4j NODES Hidden TO racing|true",
                "commit|ALTER USER racer SET PASSWORD 'another-password-123' CHANGE NOT REQUIRED|true",
                "commit|ALTER USER bystander SET PASSWORD 'another-password-123' CHANGE NOT REQUIRED|false",
                "commit|GRANT ROLE racing TO bystander|false",
                "commit|DENY READ {secret} ON GRAPH neo4j NODES Hidden TO elsewhere|false",
                "commit|DROP ROLE elsewhere|false"
            })
    void publicationOrderedBeforeAdmissionOrFinalPermissionRefusesOnlyTheUsersItReaches(
            String stage, String change, boolean reaches) throws Exception {
        var barrier = new Barrier();
        var armed = new java.util.concurrent.atomic.AtomicBoolean();
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        var observer = new org.dozerdb.security.AuthorizationLifecycle() {
            public void initialized(org.dozerdb.security.AuthorizationLease lease) {
                if (stage.equals("admission") && armed.compareAndSet(true, false)) barrier.pause();
            }

            public void beforeCommitPermission(org.dozerdb.security.AuthorizationLease lease) {
                if (stage.equals("commit") && armed.compareAndSet(true, false)) barrier.pause();
            }
        };
        try (var fixture = new Fixture(new TraceControl(), observer)) {
            for (var statement : java.util.List.of(
                    "CREATE ROLE racing AS COPY OF publisher",
                    "CREATE ROLE elsewhere AS COPY OF reader",
                    "CREATE USER racer SET PASSWORD '" + PASSWORD + "' CHANGE NOT REQUIRED",
                    "CREATE USER bystander SET PASSWORD '" + PASSWORD + "' CHANGE NOT REQUIRED",
                    "GRANT ROLE racing TO racer",
                    "GRANT ROLE elsewhere TO bystander")) fixture.policy(statement);
            var login = fixture.login("racer");
            var work = executor.submit(() -> {
                if (stage.equals("admission")) armed.set(true);
                try (var transaction = fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, login)) {
                    transaction.createNode();
                    if (stage.equals("commit")) armed.set(true);
                    transaction.commit();
                }
                return null;
            });
            try {
                barrier.awaitEntry();
                fixture.policy(change);
            } finally {
                barrier.release.countDown();
            }
            if (reaches) {
                var refused = assertThrows(
                        java.util.concurrent.ExecutionException.class,
                        () -> work.get(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS));
                assertInstanceOf(RuntimeException.class, refused.getCause());
            } else work.get(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(reaches ? 0 : 1, fixture.nodeCount());
        } finally {
            barrier.release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    /**
     * While a policy change is committing (held here after its log append, before its stores are written), a
     * transaction's admission and its final commit permission are refused, to be retried, exactly when the change
     * concerns the transaction's user. Everyone else starts and commits work while the change is still pending.
     * A change of unknown reach, here one made by in-process code, refuses everyone; and a user the server has
     * not authorized before is refused too, because whether the change concerns it is not known yet.
     */
    @org.junit.jupiter.params.ParameterizedTest(name = "{0} of {2} while pending: {1}")
    @org.junit.jupiter.params.provider.CsvSource(
            delimiter = '|',
            value = {
                "admission|own-password|racer|false",
                "commit|own-password|racer|false",
                "admission|own-password|bystander|true",
                "admission|GRANT ROLE racing TO bystander|racer|false",
                "admission|DROP USER bystander|racer|false",
                "commit|DENY READ {secret} ON GRAPH neo4j NODES Hidden TO elsewhere|racer|false",
                "admission|ALTER USER racer SET PASSWORD 'another-password-123' CHANGE NOT REQUIRED|racer|true",
                "admission|DENY READ {secret} ON GRAPH neo4j NODES Hidden TO racing|racer|true",
                "commit|DENY READ {secret} ON GRAPH neo4j NODES Hidden TO racing|racer|true",
                "commit|REVOKE ROLE racing FROM racer|racer|true",
                "admission|in-process|racer|true",
                "commit|in-process|racer|true",
                "admission|CREATE ROLE fresh|newcomer|true"
            })
    void pendingPublicationRefusesAdmissionAndFinalPermissionOnlyForTheUsersItReaches(
            String stage, String change, String subject, boolean refused) throws Exception {
        var control = new TraceControl();
        var barrier = new Barrier();
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try (var fixture = new Fixture(control)) {
            for (var statement : java.util.List.of(
                    "CREATE ROLE racing AS COPY OF publisher",
                    "CREATE ROLE elsewhere AS COPY OF reader",
                    "CREATE USER racer SET PASSWORD '" + PASSWORD + "' CHANGE NOT REQUIRED",
                    "CREATE USER bystander SET PASSWORD '" + PASSWORD + "' CHANGE NOT REQUIRED",
                    "CREATE USER newcomer SET PASSWORD '" + PASSWORD + "' CHANGE NOT REQUIRED",
                    "GRANT ROLE racing TO racer",
                    "GRANT ROLE racing TO newcomer",
                    "GRANT ROLE elsewhere TO bystander")) fixture.policy(statement);
            // The server has authorized these two before; it has never authorized the newcomer.
            for (var known : java.util.List.of("racer", "bystander"))
                try (var warm =
                        fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, fixture.login(known))) {
                    warm.commit();
                }
            boolean writes = !subject.equals("bystander");
            var login = fixture.login(subject);
            var administrator = fixture.login();
            var changing = fixture.login("bystander");
            var open = stage.equals("commit")
                    ? fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, login)
                    : null;
            if (open != null) open.createNode();
            var publication = executor.submit(() -> {
                if (change.equals("in-process")) {
                    control.armForCurrentThread("system", "AFTER_LOG", barrier::pause);
                    fixture.api("system").executeTransactionally("CREATE ROLE made_in_process");
                    return null;
                }
                boolean ownPassword = change.equals("own-password");
                try (var mutation = fixture.api("system")
                        .beginTransaction(KernelTransaction.Type.EXPLICIT, ownPassword ? changing : administrator)) {
                    // The password command commits its change while the statement runs, possibly on another thread.
                    if (ownPassword) control.arm("system", "AFTER_LOG", barrier::pause);
                    mutation.execute(
                                    ownPassword
                                            ? "ALTER CURRENT USER SET PASSWORD FROM '" + PASSWORD
                                                    + "' TO 'another-password-123'"
                                            : change)
                            .close();
                    if (!ownPassword) control.armForCurrentThread("system", "AFTER_LOG", barrier::pause);
                    mutation.commit();
                }
                return null;
            });
            try {
                barrier.awaitEntry();
                var work = executor.submit(() -> {
                    if (open != null) open.commit();
                    else
                        try (var transaction =
                                fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, login)) {
                            if (writes) transaction.createNode();
                            transaction.commit();
                        }
                    return null;
                });
                // The work ends, either way, while the change is still held: nothing waits for the policy commit.
                if (refused) {
                    var failure = assertThrows(
                            java.util.concurrent.ExecutionException.class,
                            () -> work.get(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS));
                    assertTrue(transientRefusal(failure.getCause()), () -> stackTrace(failure.getCause()));
                } else work.get(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS);
                assertFalse(publication.isDone(), "the policy change was no longer pending");
            } finally {
                barrier.release.countDown();
                if (open != null) open.close();
            }
            publication.get(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(refused || !writes ? 0 : 1, fixture.nodeCount());
        } finally {
            barrier.release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    /**
     * While a change is pending the server admits a user it does not concern on what it last read for that user.
     * What it read before an earlier, committed change took authority from the user is not that: the user is
     * refused, to be retried, and keeps nothing the earlier change took away.
     */
    @org.junit.jupiter.params.ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.ValueSource(
            strings = {
                "REVOKE ROLE racing FROM racer",
                "DENY WRITE ON GRAPH neo4j TO racing",
                "ALTER USER racer SET STATUS SUSPENDED",
                "DROP USER racer"
            })
    void authorityReadBeforeAnEarlierReachingChangeIsNotAdmittedWhileAnUnrelatedChangeIsPending(String earlier)
            throws Exception {
        var control = new TraceControl();
        var barrier = new Barrier();
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try (var fixture = new Fixture(control)) {
            for (var statement : java.util.List.of(
                    "CREATE ROLE racing AS COPY OF publisher",
                    "CREATE USER racer SET PASSWORD '" + PASSWORD + "' CHANGE NOT REQUIRED",
                    "CREATE USER bystander SET PASSWORD '" + PASSWORD + "' CHANGE NOT REQUIRED",
                    "GRANT ROLE racing TO racer")) fixture.policy(statement);
            var login = fixture.login("racer");
            try (var warm = fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, login)) {
                warm.createNode();
                warm.commit();
            }
            assertEquals(1, fixture.nodeCount());
            fixture.policy(earlier);
            var administrator = fixture.login();
            var publication = executor.submit(() -> {
                try (var mutation =
                        fixture.api("system").beginTransaction(KernelTransaction.Type.EXPLICIT, administrator)) {
                    mutation.execute("ALTER USER bystander SET PASSWORD 'another-password-123' CHANGE NOT REQUIRED")
                            .close();
                    control.armForCurrentThread("system", "AFTER_LOG", barrier::pause);
                    mutation.commit();
                }
                return null;
            });
            try {
                barrier.awaitEntry();
                var work = executor.submit(() -> {
                    try (var transaction =
                            fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, login)) {
                        transaction.createNode();
                        transaction.commit();
                    }
                    return null;
                });
                var failure = assertThrows(
                        java.util.concurrent.ExecutionException.class,
                        () -> work.get(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS));
                assertTrue(transientRefusal(failure.getCause()), () -> stackTrace(failure.getCause()));
                assertFalse(publication.isDone(), "the policy change was no longer pending");
            } finally {
                barrier.release.countDown();
            }
            publication.get(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(1, fixture.nodeCount());
        } finally {
            barrier.release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    /**
     * While a policy change is committing, a login that does not succeed tells its client nothing about the name
     * it used. A wrong password for a user the server remembers, any password for a user it has not authorized
     * before, the right password for a suspended user the server remembers, a user with only an external auth
     * provider and no native password, and a name that is no user get the same error over Bolt and the same
     * security log entry, after the same password-hashing work: one password checked, which is counted here and
     * not timed. The remembered user, whom the change does not concern, still logs in with the right password and
     * works.
     */
    @Test
    void aLoginRefusedWhileAPolicyChangeIsPendingDoesNotTellWhetherTheNameExists(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path home) throws Exception {
        var log = org.dozerdb.security.SecurityLogFile.in(home.resolve("logs"));
        var control = new TraceControl();
        var barrier = new Barrier();
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try (var checks = org.dozerdb.security.PasswordChecks.counted();
                var fixture = new Fixture(
                        control, org.dozerdb.security.AuthorizationLifecycle.NONE, null, true, log.configuration())) {
            for (var statement : java.util.List.of(
                    "CREATE USER known SET PASSWORD '" + PASSWORD + "' CHANGE NOT REQUIRED",
                    "CREATE USER unread SET PASSWORD '" + PASSWORD + "' CHANGE NOT REQUIRED",
                    "CREATE USER unseen SET PASSWORD '" + PASSWORD + "' CHANGE NOT REQUIRED",
                    "CREATE USER bystander SET PASSWORD '" + PASSWORD + "' CHANGE NOT REQUIRED",
                    "CREATE USER suspended SET PASSWORD '" + PASSWORD + "' CHANGE NOT REQUIRED",
                    "CREATE USER external SET AUTH 'oidc-fixture' {SET ID 'external-idp-id'}",
                    "GRANT ROLE reader TO known",
                    "ALTER USER suspended SET STATUS SUSPENDED")) fixture.policy(statement);
            // The server has authorized this user before; the other names it has never read.
            assertEquals("logged in", boltLogin(fixture, "known", PASSWORD));
            // The right password of a suspended user: the server reads the user, remembers it suspended, refuses.
            var outside = boltLogin(fixture, "suspended", PASSWORD);
            assertTrue(outside.contains("Neo.ClientError.Security.Unauthorized"), outside);
            log.await("attemptedUser=suspended", "reason=IDENTITY_CHANGED");
            var administrator = fixture.login();
            var publication = executor.submit(() -> {
                try (var mutation =
                        fixture.api("system").beginTransaction(KernelTransaction.Type.EXPLICIT, administrator)) {
                    mutation.execute("ALTER USER bystander SET PASSWORD 'another-password-123' CHANGE NOT REQUIRED")
                            .close();
                    control.armForCurrentThread("system", "AFTER_LOG", barrier::pause);
                    mutation.commit();
                }
                return null;
            });
            var refused = new java.util.LinkedHashMap<String, String>();
            var work = new java.util.LinkedHashMap<String, org.dozerdb.security.PasswordChecks.Work>();
            try {
                barrier.awaitEntry();
                var logins = executor.submit(() -> {
                    for (var login : java.util.List.of(
                            java.util.List.of("known", "wrong-password-123"),
                            java.util.List.of("unread", "wrong-password-123"),
                            java.util.List.of("unseen", PASSWORD),
                            java.util.List.of("suspended", PASSWORD),
                            java.util.List.of("external", PASSWORD),
                            java.util.List.of("ghost", "wrong-password-123"))) {
                        var before = checks.work();
                        refused.put(login.get(0), boltLogin(fixture, login.get(0), login.get(1)));
                        work.put(login.get(0), checks.work().since(before));
                    }
                    var before = checks.work();
                    var accepted = boltLogin(fixture, "known", PASSWORD);
                    work.put("accepted", checks.work().since(before));
                    return accepted;
                });
                assertEquals("logged in", logins.get(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS));
                assertFalse(publication.isDone(), "the policy change was no longer pending");
            } finally {
                barrier.release.countDown();
            }
            publication.get(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS);
            assertTrue(
                    refused.get("ghost").contains("Neo.TransientError.Security.AuthProviderFailed"),
                    refused.get("ghost"));
            assertEquals(1, work.get("accepted").checks(), "password checks of the accepted login");
            for (var name : refused.keySet()) {
                assertEquals(refused.get("ghost"), refused.get(name), "what the client of " + name + " was told");
                assertEquals(work.get("accepted"), work.get(name), "the password-hashing work for " + name);
                log.await("attemptedUser=" + name, "DENIED");
            }
            var written = new java.util.LinkedHashMap<String, java.util.List<java.util.Map<String, Object>>>();
            var outsideRefusals = 0;
            for (var entry : log.entries())
                if (entry.get("dozerdb") instanceof java.util.Map<?, ?> event
                        && refused.containsKey(event.get("attemptedUser"))
                        && !"SUCCESS".equals(event.get("outcome"))) {
                    // The suspended user's refusal before the change, which only the right password reaches.
                    if ("IDENTITY_CHANGED".equals(event.get("reason"))) {
                        assertEquals("suspended", event.get("attemptedUser"), log.text());
                        outsideRefusals++;
                        continue;
                    }
                    var comparable = new java.util.TreeMap<String, Object>();
                    event.forEach((field, value) -> comparable.put((String) field, value));
                    // What differs between any two logins: the entry, the connection and the name the client sent.
                    for (var own : java.util.List.of(
                            "eventId", "eventTime", "sequence", "source", "connectionId", "attemptedUser"))
                        assertNotNull(comparable.remove(own), own);
                    written.computeIfAbsent((String) event.get("attemptedUser"), name -> new java.util.ArrayList<>())
                            .add(comparable);
                }
            assertEquals(1, outsideRefusals, log.text());
            assertEquals(1, written.get("ghost").size(), log.text());
            var ghost = written.get("ghost").get(0);
            assertEquals("TRUST_FAILURE", ghost.get("action"), log.text());
            assertEquals("DENIED", ghost.get("outcome"), log.text());
            assertEquals("PROVIDER_UNAVAILABLE", ghost.get("reason"), log.text());
            for (var name : refused.keySet())
                assertEquals(written.get("ghost"), written.get(name), "the security log entry for " + name);
        } finally {
            barrier.release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    /** What a Bolt client is told when it logs in and reads: {@code logged in}, or everything its error states. */
    private static String boltLogin(Fixture fixture, String name, String password) {
        try (var driver = GraphDatabase.driver(fixture.server.boltURI(), AuthTokens.basic(name, password));
                var session = driver.session(SessionConfig.forDatabase("neo4j"))) {
            session.run("RETURN 1").consume();
            return "logged in";
        } catch (org.neo4j.driver.exceptions.Neo4jException failure) {
            return failure.getClass().getName() + " " + failure.code() + " " + failure.gqlStatus() + " "
                    + failure.statusDescription() + " " + failure.getMessage();
        }
    }

    /** Whether a failure asks its client to retry: a transient status anywhere in its causes. */
    private static boolean transientRefusal(Throwable failure) {
        for (var cause = failure; cause != null; cause = cause.getCause())
            if (cause instanceof org.neo4j.kernel.api.exceptions.Status.HasStatus known
                    && known.status().code().classification()
                            == org.neo4j.kernel.api.exceptions.Status.Classification.TransientError) return true;
        return false;
    }

    private static String stackTrace(Throwable failure) {
        var text = new java.io.StringWriter();
        failure.printStackTrace(new java.io.PrintWriter(text));
        return text.toString();
    }

    /**
     * The server remembers what a bounded number of policy changes reached. A transaction open across more
     * unrelated changes than that keeps its authority, and so does work it derives afterwards. A security context
     * that server-side code kept outside any transaction is trusted across unrelated changes only while they are
     * remembered: past the bound it counts as changed and is refused.
     */
    @Test
    void moreUnrelatedChangesThanAreRememberedLeaveAnOpenTransactionItsAuthorityButEndAKeptContext() throws Exception {
        var reads = new AuthorizationConcurrencyIntegrationTest.Reads("racer");
        try (var fixture = new Fixture(new TraceControl(), reads)) {
            for (var statement : java.util.List.of(
                    "CREATE USER racer SET PASSWORD '" + PASSWORD + "' CHANGE NOT REQUIRED",
                    "CREATE USER bystander SET PASSWORD '" + PASSWORD + "' CHANGE NOT REQUIRED",
                    "GRANT ROLE publisher TO racer")) fixture.policy(statement);
            var kept = new java.util.concurrent.atomic.AtomicReference<
                    org.neo4j.internal.kernel.api.security.SecurityContext>();
            var login = fixture.login("racer");
            // Server-side code that keeps the security context an admission authorized, outside any transaction.
            var keeping =
                    new org.neo4j.internal.kernel.api.security.LoginContext(login.subject(), login.connectionInfo()) {
                        @Override
                        public org.neo4j.internal.kernel.api.security.SecurityContext authorize(
                                IdLookup lookup,
                                org.neo4j.kernel.database.PrivilegeDatabaseReference database,
                                org.neo4j.internal.kernel.api.security.AbstractSecurityLog log) {
                            var authorized = login.authorize(lookup, database, log);
                            kept.compareAndSet(null, authorized);
                            return authorized;
                        }
                    };
            try (var parent = fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, keeping)) {
                parent.createNode();
                fixture.policy("ALTER USER bystander SET STATUS SUSPENDED");
                // One unrelated change is remembered: the kept context is still the racer's authority.
                try (var again = fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, kept.get())) {
                    again.createNode();
                    again.commit();
                }
                try (var system = fixture.admin.session(SessionConfig.forDatabase("system"))) {
                    reads.count.set(0);
                    // More changes than the server remembers (NativePolicy.REACH_HISTORY, 4096).
                    for (int change = 0; change < 4200; change++)
                        system.run("ALTER USER bystander SET STATUS " + (change % 2 == 0 ? "ACTIVE" : "SUSPENDED"))
                                .consume();
                }
                assertEquals(0, reads.count.get());
                // A pooled login survives history loss only by taking a fresh locked read.
                try (var fresh = fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, login)) {
                    fresh.commit();
                }
                assertTrue(reads.count.getAndSet(0) > 0);
                try (var child = fixture.api("neo4j")
                        .beginTransaction(KernelTransaction.Type.EXPLICIT, parent.securityContext())) {
                    child.createNode();
                    child.commit();
                }
                assertEquals(0, reads.count.get());
                assertThrows(
                        org.neo4j.graphdb.security.AuthorizationViolationException.class, () -> fixture.api("neo4j")
                                .beginTransaction(KernelTransaction.Type.EXPLICIT, kept.get())
                                .close());
                parent.commit();
            }
            assertEquals(3, fixture.nodeCount());
        }
    }

    @Test
    void durablePolicyAwaitingPublicationRefusesNewCommitPermissionWithoutWaitingForStorage() throws Exception {
        var control = new TraceControl();
        var barrier = new Barrier();
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try (var fixture = new Fixture(control);
                var graph = fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, fixture.login())) {
            graph.createNode(org.neo4j.graphdb.Label.label("DuringPublication"));
            var login = fixture.login();
            var publication = executor.submit(() -> {
                try (var mutation = fixture.api("system").beginTransaction(KernelTransaction.Type.EXPLICIT, login)) {
                    mutation.execute(reaching("pending_role")).close();
                    control.armForCurrentThread("system", "AFTER_LOG", barrier::pause);
                    mutation.commit();
                }
            });
            try {
                barrier.awaitEntry();
                var commit = executor.submit(() -> assertThrows(RuntimeException.class, graph::commit));
                commit.get(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS);
            } finally {
                barrier.release.countDown();
                publication.get(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS);
            }
            assertEquals(0, fixture.nodeCount());
            fixture.policy("CREATE ROLE after_pending_role");
        } finally {
            barrier.release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    @Test
    void ownPolicyPublicationCannotAuthorizeALaterReadOnlyCommit() throws Exception {
        try (var fixture = new Fixture();
                var outer = fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, fixture.login())) {
            var context = outer.securityContext();
            try (var mutation = fixture.api("system").beginTransaction(KernelTransaction.Type.EXPLICIT, context)) {
                mutation.execute("CREATE ROLE ordering_role").close();
                // The change reaches its own author: only then does it end the author's open work.
                mutation.execute("GRANT ROLE ordering_role TO neo4j").close();
                mutation.commit();
            }
            // The origin's eager cancellation is intentionally skipped so its policy response can finish.
            // That exception must not grant another irreversible-action permission to the outer transaction.
            assertTrue(outer.kernelTransaction().getReasonIfTerminated().isEmpty());
            assertThrows(RuntimeException.class, outer::commit);
            try (var system = fixture.admin.session(SessionConfig.forDatabase("system"))) {
                assertEquals(
                        1,
                        system.run("SHOW ROLES YIELD role WHERE role = 'ordering_role' RETURN count(*) AS n")
                                .single()
                                .get("n")
                                .asLong());
            }
        }
    }

    /**
     * The complement of the test above: an author's policy change that does not concern the author leaves the
     * author's other open work as it was, so the outer transaction still commits what it wrote.
     */
    @Test
    void ownPolicyPublicationThatDoesNotConcernItsAuthorLeavesTheOuterTransactionAbleToCommit() throws Exception {
        try (var fixture = new Fixture();
                var outer = fixture.api("neo4j").beginTransaction(KernelTransaction.Type.EXPLICIT, fixture.login())) {
            outer.createNode();
            var context = outer.securityContext();
            try (var mutation = fixture.api("system").beginTransaction(KernelTransaction.Type.EXPLICIT, context)) {
                mutation.execute("CREATE ROLE ordering_role").close();
                mutation.commit();
            }
            assertTrue(outer.kernelTransaction().getReasonIfTerminated().isEmpty());
            outer.commit();
            assertEquals(1, fixture.nodeCount());
            try (var system = fixture.admin.session(SessionConfig.forDatabase("system"))) {
                assertEquals(
                        1,
                        system.run("SHOW ROLES YIELD role WHERE role = 'ordering_role' RETURN count(*) AS n")
                                .single()
                                .get("n")
                                .asLong());
            }
        }
    }

    /**
     * A policy change that reaches every user, the administrator who makes it included: a privilege of PUBLIC.
     * A change that concerns other users or roles only would end nobody's work here.
     */
    private static String reaching(String tag) {
        return "DENY READ {" + tag + "} ON GRAPH neo4j NODES Revoked TO PUBLIC";
    }

    private static final class Fixture implements AutoCloseable {
        final org.neo4j.harness.Neo4j server;
        final org.neo4j.driver.Driver admin;

        Fixture() {
            this(new TraceControl());
        }

        Fixture(TraceControl trace) {
            this(trace, org.dozerdb.security.AuthorizationLifecycle.NONE);
        }

        Fixture(TraceControl trace, org.dozerdb.security.AuthorizationLifecycle lifecycle) {
            this(trace, lifecycle, null, true);
        }

        Fixture(
                TraceControl trace,
                org.dozerdb.security.AuthorizationLifecycle lifecycle,
                java.nio.file.Path data,
                boolean bootstrap) {
            this(trace, lifecycle, data, bootstrap, null);
        }

        /** @param logging the server's logging configuration, or {@code null} for the default */
        Fixture(
                TraceControl trace,
                org.dozerdb.security.AuthorizationLifecycle lifecycle,
                java.nio.file.Path data,
                boolean bootstrap,
                java.nio.file.Path logging) {
            var builder = new org.neo4j.harness.internal.DozerDbInProcessNeo4jBuilder() {
                @Override
                protected org.neo4j.dbms.api.DatabaseManagementService createNeo(
                        org.neo4j.configuration.Config config,
                        org.neo4j.graphdb.facade.ExternalDependencies dependencies) {
                    var extra = dependencies.dependencies() == null
                            ? new org.neo4j.collection.Dependencies()
                            : new org.neo4j.collection.Dependencies(dependencies.dependencies());
                    extra.satisfyDependency(trace.tracers());
                    if (trace.preallocation) extra.satisfyDependency(trace.commitProcesses());
                    extra.satisfyDependency(lifecycle);
                    return super.createNeo(
                            config,
                            org.neo4j.graphdb.facade.GraphDatabaseDependencies.newDependencies(dependencies)
                                    .dependencies(extra));
                }
            }.withDisabledServer()
                    .withProcedure(IndependentEffect.class)
                    .withProcedure(StepwiseEffect.class)
                    .withConfig(GraphDatabaseSettings.auth_enabled, true)
                    .withConfig(GraphDatabaseSettings.max_concurrent_transactions, 16);
            if (data != null) builder.withConfig(GraphDatabaseSettings.data_directory, data);
            if (logging != null) builder.withConfig(GraphDatabaseSettings.server_logging_config_path, logging);
            server = builder.build();
            if (bootstrap)
                try (var bootstrapDriver = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                        var system = bootstrapDriver.session(SessionConfig.forDatabase("system"))) {
                    system.run(
                                    "ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO $password",
                                    java.util.Map.of("password", PASSWORD))
                            .consume();
                } catch (RuntimeException | Error failure) {
                    server.printLogs(System.out);
                    server.close();
                    throw failure;
                }
            admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", PASSWORD));
        }

        GraphDatabaseAPI api(String database) {
            return (GraphDatabaseAPI) server.databaseManagementService().database(database);
        }

        org.neo4j.internal.kernel.api.security.LoginContext login() throws Exception {
            return login("neo4j");
        }

        org.neo4j.internal.kernel.api.security.LoginContext login(String principal) throws Exception {
            return api("neo4j")
                    .getDependencyResolver()
                    .resolveDependency(org.neo4j.kernel.api.security.AuthManager.class)
                    .login(
                            org.neo4j.kernel.api.security.AuthToken.newBasicAuthToken(principal, PASSWORD),
                            org.neo4j.internal.kernel.api.connectioninfo.ClientConnectionInfo.EMBEDDED_CONNECTION);
        }

        void policy(String query) {
            try (var session = admin.session(SessionConfig.forDatabase("system"))) {
                session.run(query).consume();
            }
        }

        long nodeCount() {
            try (var session = admin.session(SessionConfig.forDatabase("neo4j"))) {
                return session.run("MATCH (n) RETURN count(n) AS n")
                        .single()
                        .get("n")
                        .asLong();
            }
        }

        @Override
        public void close() {
            admin.close();
            server.close();
        }
    }

    static final class Barrier {
        final java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);

        void pause() {
            entered.countDown();
            try {
                if (!release.await(2 * WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS))
                    throw new IllegalStateException("Ordering test barrier timed out");
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(failure);
            }
        }

        void awaitEntry() throws InterruptedException {
            assertTrue(entered.await(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    /** Existing tracing interfaces supply barriers; authentication, kernel, WAL and stores remain real. */
    private static final class TraceControl {
        private record Armed(String database, String stage, Thread thread, String user, Runnable action) {}

        private final java.util.concurrent.atomic.AtomicReference<Armed> armed =
                new java.util.concurrent.atomic.AtomicReference<>();

        /**
         * Set before the server is built. Every commit then preallocates store space before it appends to the
         * transaction log, as with Neo4j's out-of-disk-space protection on, and stage {@code PREALLOCATE} is
         * reached as that step begins.
         */
        volatile boolean preallocation;

        /** The database whose commit this thread began last; a commit preallocates on the thread that began it. */
        private final ThreadLocal<String> committing = new ThreadLocal<>();

        /** Throws {@code failure} as it is, checked or not, from an armed action. */
        @SuppressWarnings("unchecked")
        static <T extends Throwable> void raise(Throwable failure) throws T {
            throw (T) failure;
        }

        /**
         * Neo4j's own commit process over the real storage engine and log, with preallocation on. Only the call
         * that preallocates is observed.
         */
        org.neo4j.kernel.impl.api.TransactionalProcessFactory commitProcesses() {
            var real = new org.neo4j.kernel.impl.factory.DefaultTransactionalProcessFactory();
            return (org.neo4j.kernel.impl.api.TransactionalProcessFactory) java.lang.reflect.Proxy.newProxyInstance(
                    org.neo4j.kernel.impl.api.TransactionalProcessFactory.class.getClassLoader(),
                    new Class<?>[] {org.neo4j.kernel.impl.api.TransactionalProcessFactory.class},
                    (proxy, method, arguments) -> {
                        if (method.getName().equals("create")) {
                            var types = method.getParameterTypes();
                            boolean preallocates = false;
                            for (int i = 0; i < types.length; i++) {
                                if (types[i] == org.neo4j.storageengine.api.StorageEngine.class)
                                    arguments[i] = observed((org.neo4j.storageengine.api.StorageEngine) arguments[i]);
                                // The first flag is the one that turns preallocation on.
                                if (types[i] == boolean.class && !preallocates) {
                                    arguments[i] = true;
                                    preallocates = true;
                                }
                            }
                            assertTrue(preallocates, "The commit process factory no longer takes a preallocation flag");
                        }
                        try {
                            return method.invoke(real, arguments);
                        } catch (java.lang.reflect.InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                    });
        }

        /** The user a commit is made for, or {@code null} for one the server makes itself, which names none. */
        private static String userOf(org.neo4j.storageengine.api.StorageEngineTransaction committed) {
            try {
                return committed.subject().getUsername();
            } catch (RuntimeException unnamed) {
                return null;
            }
        }

        private org.neo4j.storageengine.api.StorageEngine observed(org.neo4j.storageengine.api.StorageEngine engine) {
            return (org.neo4j.storageengine.api.StorageEngine) java.lang.reflect.Proxy.newProxyInstance(
                    org.neo4j.storageengine.api.StorageEngine.class.getClassLoader(),
                    new Class<?>[] {org.neo4j.storageengine.api.StorageEngine.class},
                    (proxy, method, arguments) -> {
                        if (method.getName().equals("preAllocateStoreFilesForCommands")) {
                            var database = committing.get();
                            // The first argument is the transaction being committed; it names its user.
                            var committed = (org.neo4j.storageengine.api.StorageEngineTransaction) arguments[0];
                            if (database != null && committed != null) hit(database, "PREALLOCATE", userOf(committed));
                        }
                        try {
                            return method.invoke(engine, arguments);
                        } catch (java.lang.reflect.InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                    });
        }

        void arm(String database, String stage, Runnable action) {
            assertTrue(armed.compareAndSet(null, new Armed(database, stage, null, null, action)));
        }

        void armForCurrentThread(String database, String stage, Runnable action) {
            assertTrue(armed.compareAndSet(null, new Armed(database, stage, Thread.currentThread(), null, action)));
        }

        /** Armed for the commits of one user only: a commit the server makes of its own accord is passed over. */
        void armForUser(String database, String stage, String user, Runnable action) {
            assertTrue(armed.compareAndSet(null, new Armed(database, stage, null, user, action)));
        }

        void hit(String database, String stage) {
            hit(database, stage, null);
        }

        /** @param user the user whose transaction reached the stage, or {@code null} where it is not known */
        void hit(String database, String stage, String user) {
            var next = armed.get();
            if (next != null
                    && next.database().equals(database)
                    && next.stage().equals(stage)
                    && (next.thread() == null || next.thread() == Thread.currentThread())
                    && (next.user() == null || next.user().equals(user))
                    && armed.compareAndSet(next, null)) next.action().run();
        }

        org.neo4j.kernel.monitoring.tracing.Tracers tracers() {
            return new org.neo4j.kernel.monitoring.tracing.Tracers() {
                public org.neo4j.io.pagecache.tracing.PageCacheTracer getPageCacheTracer() {
                    return org.neo4j.io.pagecache.tracing.PageCacheTracer.NULL;
                }

                public org.neo4j.lock.LockTracer getLockTracer() {
                    return org.neo4j.lock.LockTracer.NONE;
                }

                public org.neo4j.io.pagecache.tracing.version.VersionStorageTracer getVersionStorageTracer(
                        org.neo4j.kernel.database.NamedDatabaseId database) {
                    return org.neo4j.io.pagecache.tracing.version.VersionStorageTracer.NULL;
                }

                public org.neo4j.kernel.impl.transaction.tracing.DatabaseTracer getDatabaseTracer(
                        org.neo4j.kernel.database.NamedDatabaseId database) {
                    return proxy(
                            org.neo4j.kernel.impl.transaction.tracing.DatabaseTracer.class,
                            org.neo4j.kernel.impl.transaction.tracing.DatabaseTracer.NULL,
                            (method, result) -> {
                                if (!method.equals("beginTransaction")) return result;
                                hit(database.name(), "INITIALIZING");
                                return proxy(
                                        org.neo4j.kernel.impl.transaction.tracing.TransactionEvent.class,
                                        org.neo4j.kernel.impl.transaction.tracing.TransactionEvent.NULL,
                                        (event, value) -> {
                                            if (!event.equals("beginCommitEvent")) return value;
                                            committing.set(database.name());
                                            return proxy(
                                                    org.neo4j.kernel.impl.transaction.tracing.TransactionWriteEvent
                                                            .class,
                                                    org.neo4j.kernel.impl.transaction.tracing.TransactionWriteEvent
                                                            .NULL,
                                                    (write, writeValue) -> {
                                                        if (write.equals("beginLogAppend"))
                                                            hit(database.name(), "BEFORE_LOG");
                                                        if (write.equals("beginStoreApply")) {
                                                            hit(database.name(), "AFTER_LOG");
                                                            return proxy(
                                                                    org.neo4j.kernel.impl.transaction.tracing
                                                                            .StoreApplyEvent.class,
                                                                    (org.neo4j.kernel.impl.transaction.tracing
                                                                                    .StoreApplyEvent)
                                                                            writeValue,
                                                                    (apply, applied) -> {
                                                                        if (apply.equals("close"))
                                                                            hit(database.name(), "AFTER_APPLY");
                                                                        return applied;
                                                                    });
                                                        }
                                                        return writeValue;
                                                    });
                                        });
                            });
                }
            };
        }

        private static <T> T proxy(
                Class<T> type, T delegate, java.util.function.BiFunction<String, Object, Object> result) {
            return type.cast(java.lang.reflect.Proxy.newProxyInstance(
                    type.getClassLoader(), new Class<?>[] {type}, (proxy, method, arguments) -> {
                        try {
                            return result.apply(method.getName(), method.invoke(delegate, arguments));
                        } catch (java.lang.reflect.InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                    }));
        }
    }
}
