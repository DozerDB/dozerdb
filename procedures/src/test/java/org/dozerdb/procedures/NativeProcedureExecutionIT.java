/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.dozerdb.procedures;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import org.dozerdb.security.SecurityLogFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.configuration.connectors.BoltConnector;
import org.neo4j.driver.*;
import org.neo4j.driver.exceptions.ClientException;
import org.neo4j.harness.Neo4j;

class NativeProcedureExecutionIT {
    @Test
    void namedExecuteAndBoostAuthorizeAdminProcedureWithoutGrantingLaterAdministration() {
        try (var fixture = new Fixture();
                var graph = fixture.worker.session(SessionConfig.forDatabase("neo4j"))) {
            fixture.policy("GRANT EXECUTE PROCEDURE dbms.setConfig* ON DBMS TO caller");
            denied(graph, "CALL dbms.setConfigValue('db.logs.query.enabled', 'INFO')");
            fixture.policy("GRANT EXECUTE BOOSTED PROCEDURE dbms.setConfig?alue ON DBMS TO caller");
            graph.run("CALL dbms.setConfigValue('db.logs.query.enabled', 'INFO')")
                    .consume();
            assertEquals("INFO", fixture.setting());
            try (var system = fixture.worker.session(SessionConfig.forDatabase("system"))) {
                denied(system, "CREATE ROLE forbidden");
            }
            fixture.policy("DENY EXECUTE PROCEDURE dbms.set* ON DBMS TO refusal");
            denied(graph, "CALL dbms.setConfigValue('db.logs.query.enabled', 'OFF')");
            assertEquals("INFO", fixture.setting());
        }
    }

    @Test
    void adminPrivilegeSuppliesBothRightsAndEveryApplicableDenyWins() {
        try (var fixture = new Fixture();
                var graph = fixture.worker.session(SessionConfig.forDatabase("neo4j"))) {
            fixture.policy("GRANT EXECUTE ADMIN PROCEDURES ON DBMS TO caller");
            graph.run("CALL dbms.setConfigValue('db.logs.query.enabled', 'INFO')")
                    .consume();
            assertEquals("INFO", fixture.setting());
            // Admin grouping does not grant ordinary non-admin procedures or functions.
            denied(graph, "CALL db.labels()");
            for (String privilege : java.util.List.of(
                    "EXECUTE PROCEDURE dbms.set*", "EXECUTE BOOSTED PROCEDURE dbms.*", "EXECUTE ADMIN PROCEDURES")) {
                fixture.policy("DENY " + privilege + " ON DBMS TO refusal");
                denied(graph, "CALL dbms.setConfigValue('db.logs.query.enabled', 'OFF')");
                assertEquals("INFO", fixture.setting());
                fixture.policy("REVOKE DENY " + privilege + " ON DBMS FROM refusal");
                graph.run("CALL dbms.setConfigValue('db.logs.query.enabled', 'INFO')")
                        .consume();
            }
        }
    }

    @Test
    void boostedAdministrativeActionIsInvocationScopedAndRetainsTheNativeActor(@TempDir Path home) throws Exception {
        var log = SecurityLogFile.in(home.resolve("logs"));
        try (var fixture = new Fixture(false, log.configuration());
                var system = fixture.worker.session(SessionConfig.forDatabase("system"))) {
            fixture.policy("GRANT EXECUTE PROCEDURE probe.admin ON DBMS TO caller");
            denied(system, "CALL probe.admin()");
            fixture.policy("GRANT EXECUTE BOOSTED PROCEDURE probe.admin ON DBMS TO caller");
            system.run("CALL probe.admin()").consume();
            assertEquals(
                    1,
                    fixture.system
                            .run("SHOW ROLES YIELD role WHERE role = 'from_procedure' RETURN role")
                            .list()
                            .size());
            var evidence = log.policyEvents();
            assertTrue(
                    evidence.stream()
                            .anyMatch(event -> "worker".equals(event.get("actor"))
                                    && String.valueOf(event.get("action")).contains("CREATE_ROLE")),
                    evidence.toString());
            denied(system, "CREATE ROLE outside_procedure");
        }
    }

    @Test
    void procedureExecuteAndBoostRemainIndependentAcrossWildcardGrantsAndDenies() {
        try (var fixture = new Fixture();
                var graph = fixture.worker.session(SessionConfig.forDatabase("neo4j"))) {
            denied(graph, "CALL probe.read()");
            fixture.policy("GRANT EXECUTE BOOSTED PROCEDURE probe.r* ON DBMS TO caller");
            denied(graph, "CALL probe.read()");
            fixture.policy("GRANT EXECUTE PROCEDURE probe.rea? ON DBMS TO caller");
            assertObservation(graph.run("CALL probe.read()").single(), 2);
            fixture.policy("DENY EXECUTE BOOSTED PROCEDURE probe.* ON DBMS TO refusal");
            assertObservation(graph.run("CALL probe.read()").single(), 0);
            fixture.policy("REVOKE DENY EXECUTE BOOSTED PROCEDURE probe.* ON DBMS FROM refusal");
            assertObservation(graph.run("CALL probe.read()").single(), 2);
            fixture.policy("DENY EXECUTE PROCEDURE probe.r* ON DBMS TO refusal");
            denied(graph, "CALL probe.read()");
            assertEquals(
                    0,
                    graph.run("MATCH (n) RETURN count(n) AS visible")
                            .single()
                            .get("visible")
                            .asLong());
        }
    }

    @Test
    void scalarFunctionUsesItsOwnWildcardExecuteAndBoostPermissions() {
        try (var fixture = new Fixture();
                var graph = fixture.worker.session(SessionConfig.forDatabase("neo4j"))) {
            String query = "RETURN probe.scalar() AS visible";
            denied(graph, query);
            fixture.policy("GRANT EXECUTE BOOSTED FUNCTION probe.s* ON DBMS TO caller");
            denied(graph, query);
            fixture.policy("GRANT EXECUTE FUNCTION probe.scala? ON DBMS TO caller");
            assertEquals(2, graph.run(query).single().get("visible").asLong());
            fixture.policy("DENY EXECUTE BOOSTED FUNCTION probe.* ON DBMS TO refusal");
            assertEquals(0, graph.run(query).single().get("visible").asLong());
            fixture.policy("REVOKE DENY EXECUTE BOOSTED FUNCTION probe.* ON DBMS FROM refusal");
            assertEquals(2, graph.run(query).single().get("visible").asLong());
            fixture.policy("DENY EXECUTE FUNCTION probe.s* ON DBMS TO refusal");
            denied(graph, query);
            assertEquals(
                    0,
                    graph.run("MATCH (n) RETURN count(n) AS visible")
                            .single()
                            .get("visible")
                            .asLong());
        }
    }

    @Test
    void aggregationChecksCreationUpdateAndResultUnderItsOwnPermissions() {
        try (var fixture = new Fixture();
                var graph = fixture.worker.session(SessionConfig.forDatabase("neo4j"))) {
            String query = "UNWIND [1, 2] AS value RETURN probe.aggregate(value) AS counts";
            fixture.policy("GRANT EXECUTE BOOSTED FUNCTION probe.agg* ON DBMS TO caller");
            denied(graph, query);
            fixture.policy("GRANT EXECUTE FUNCTION probe.aggregat? ON DBMS TO caller");
            assertEquals(
                    java.util.List.of(2L, 4L, 2L),
                    graph.run(query).single().get("counts").asList());
            fixture.policy("DENY EXECUTE BOOSTED FUNCTION probe.* ON DBMS TO refusal");
            assertEquals(
                    java.util.List.of(0L, 0L, 0L),
                    graph.run(query).single().get("counts").asList());
            fixture.policy("REVOKE DENY EXECUTE BOOSTED FUNCTION probe.* ON DBMS FROM refusal");
            assertEquals(
                    java.util.List.of(2L, 4L, 2L),
                    graph.run(query).single().get("counts").asList());
            fixture.policy("DENY EXECUTE FUNCTION probe.agg* ON DBMS TO refusal");
            denied(graph, query);
            assertEquals(
                    0,
                    graph.run("MATCH (n) RETURN count(n) AS visible")
                            .single()
                            .get("visible")
                            .asLong());
        }
    }

    @Test
    void nestedAggregationBoostUsesAggregationIdsAndRestoresTheOuterContext() {
        try (var fixture = new Fixture();
                var graph = fixture.worker.session(SessionConfig.forDatabase("neo4j"))) {
            fixture.policy("GRANT EXECUTE PROCEDURE probe.nested ON DBMS TO caller");
            fixture.policy("GRANT EXECUTE FUNCTION probe.aggregate ON DBMS TO caller");
            fixture.policy("GRANT EXECUTE BOOSTED FUNCTION probe.aggregate ON DBMS TO caller");
            var row = graph.run("CALL probe.nested()").single();
            assertEquals(java.util.List.of(2L, 4L, 2L), row.get("counts").asList());
            assertEquals(0, row.get("after").asLong());
            // Broad scalar boost must not override a deny in the independent aggregation namespace.
            fixture.policy("GRANT EXECUTE BOOSTED FUNCTION * ON DBMS TO caller");
            fixture.policy("DENY EXECUTE BOOSTED FUNCTION probe.aggregate ON DBMS TO refusal");
            row = graph.run("CALL probe.nested()").single();
            assertEquals(java.util.List.of(0L, 0L, 0L), row.get("counts").asList());
            assertEquals(0, row.get("after").asLong());
            fixture.policy("GRANT EXECUTE BOOSTED PROCEDURE probe.nested ON DBMS TO caller");
            fixture.policy("DENY EXECUTE FUNCTION probe.agg* ON DBMS TO refusal");
            denied(graph, "CALL probe.nested()");
        }
    }

    @Test
    void failedNestedScalarAggregationAndLazyCallsRestoreTheRealOuterPrincipal() throws Exception {
        try (var fixture = new Fixture();
                var graph = fixture.worker.session(SessionConfig.forDatabase("neo4j"))) {
            fixture.policy("GRANT EXECUTE PROCEDURE probe.nestedFailure, probe.lazy, probe.read ON DBMS TO caller");
            fixture.policy("GRANT EXECUTE FUNCTION probe.fail, probe.aggregate ON DBMS TO caller");
            fixture.policy("GRANT EXECUTE BOOSTED PROCEDURE probe.lazy ON DBMS TO caller");
            fixture.policy("GRANT EXECUTE BOOSTED FUNCTION probe.fail, probe.aggregate ON DBMS TO caller");
            var database = (org.neo4j.kernel.internal.GraphDatabaseAPI)
                    fixture.server.databaseManagementService().database("neo4j");
            var authentication =
                    database.getDependencyResolver().resolveDependency(org.neo4j.kernel.api.security.AuthManager.class);
            for (String kind : java.util.List.of("scalar", "lazy", "aggregate-update", "aggregate-result")) {
                // Public failure and fresh work first. A failed statement terminates its transaction.
                assertThrows(
                        org.neo4j.driver.exceptions.Neo4jException.class,
                        () -> graph.run("CALL probe.nestedFailure($kind)", java.util.Map.of("kind", kind))
                                .consume());
                assertObservation(graph.run("CALL probe.read()").single(), 0);
                var login = authentication.login(
                        org.neo4j.kernel.api.security.AuthToken.newBasicAuthToken("worker", "worker-password-123"),
                        org.neo4j.internal.kernel.api.connectioninfo.ClientConnectionInfo.EMBEDDED_CONNECTION);
                try (var transaction =
                        database.beginTransaction(org.neo4j.kernel.api.KernelTransaction.Type.EXPLICIT, login)) {
                    var kernel = transaction.kernelTransaction();
                    var failure = assertThrows(RuntimeException.class, () -> {
                        try (var result = transaction.execute(
                                "CALL probe.nestedFailure($kind)", java.util.Map.of("kind", kind))) {
                            while (result.hasNext()) result.next();
                        }
                    });
                    assertTrue(failure.getMessage().contains("fixture failure visible=2"), failure.toString());
                    var restored = kernel.securityContext();
                    assertEquals("worker", restored.subject().authenticatedUser());
                    assertEquals("worker", restored.subject().executingUser());
                    assertFalse(restored.isAuthDisabled());
                    assertFalse(restored.mode().allowsTraverseAllLabels());
                    assertFalse(
                            restored.allowsAdminAction(org.neo4j.internal.kernel.api.security.AdminActionOnResource.ALL)
                                    .allowsAccess());
                }
            }
        }
    }

    @Test
    void lazyPullAndEarlyCloseRestoreTheSameNativeTransaction() {
        try (var fixture = new Fixture();
                var graph = fixture.worker.session(SessionConfig.builder()
                        .withDatabase("neo4j")
                        .withFetchSize(1)
                        .build())) {
            fixture.policy("GRANT EXECUTE PROCEDURE probe.lazy ON DBMS TO caller");
            fixture.policy("GRANT EXECUTE BOOSTED PROCEDURE probe.lazy ON DBMS TO caller");
            for (String query : java.util.List.of(
                    "CALL probe.lazy(false)",
                    "CALL probe.lazy(false) YIELD visible, authenticating, executing, authDisabled RETURN * LIMIT 1")) {
                try (var transaction = graph.beginTransaction()) {
                    var rows = transaction.run(query).list();
                    assertEquals(query.contains("LIMIT") ? 1 : 2, rows.size());
                    rows.forEach(row -> assertObservation(row, 2));
                    assertEquals(
                            0,
                            transaction
                                    .run("MATCH (n) RETURN count(n) AS visible")
                                    .single()
                                    .get("visible")
                                    .asLong());
                    transaction.commit();
                }
            }
            fixture.policy("DENY EXECUTE BOOSTED PROCEDURE probe.* ON DBMS TO refusal");
            var rows = graph.run("CALL probe.lazy(false)").list();
            assertEquals(2, rows.size());
            rows.forEach(row -> assertObservation(row, 0));
        }
    }

    @Test
    void convenienceTransactionsKeepCallerAuthorityEvenWithUnrestrictedInstallation() {
        for (boolean unrestricted : new boolean[] {false, true}) {
            try (var fixture = new Fixture(unrestricted);
                    var graph = fixture.worker.session(SessionConfig.forDatabase("neo4j"))) {
                denied(graph, "CALL probe.convenience()");
                fixture.policy(
                        "GRANT EXECUTE PROCEDURE probe.convenience, probe.convenienceWrite, probe.read ON DBMS TO caller");
                assertConvenience(graph, 0);
                denied(graph, "CALL probe.convenienceWrite()");
                assertEquals(2, fixture.nodeCount());
                fixture.policy("GRANT EXECUTE BOOSTED PROCEDURE probe.convenience ON DBMS TO caller");
                assertConvenience(graph, 2);
                fixture.policy("GRANT EXECUTE BOOSTED PROCEDURE probe.convenienceWrite ON DBMS TO caller");
                graph.run("CALL probe.convenienceWrite()").consume();
                assertEquals(3, fixture.nodeCount());
                fixture.policy("DENY EXECUTE PROCEDURE probe.convenience* ON DBMS TO refusal");
                denied(graph, "CALL probe.convenienceWrite()");
                assertEquals(3, fixture.nodeCount());
                assertEquals(
                        0,
                        graph.run("MATCH (n) RETURN count(n) AS visible")
                                .single()
                                .get("visible")
                                .asLong());
            }
        }
    }

    private static void assertConvenience(Session graph, long visible) {
        var expected = java.util.Map.of(
                "visible", visible, "authenticating", "worker", "executing", "worker", "authDisabled", false);
        assertEquals(
                java.util.List.of(expected, expected, expected),
                graph.run("CALL probe.convenience()")
                        .single()
                        .get("observations")
                        .asList(value -> value.asMap()));
    }

    public static class Convenience {
        public java.util.List<java.util.Map<String, Object>> observations;

        Convenience(java.util.List<java.util.Map<String, Object>> observations) {
            this.observations = observations;
        }
    }

    public static class Nested {
        public java.util.List<Long> counts;
        public long after;

        Nested(java.util.List<Long> counts, long after) {
            this.counts = counts;
            this.after = after;
        }
    }

    public static class Aggregate {
        private final org.neo4j.graphdb.Transaction transaction;
        private final long atCreation;
        private long atUpdates;
        private boolean failAtResult;

        Aggregate(org.neo4j.graphdb.Transaction transaction) {
            this.transaction = transaction;
            atCreation = Probe.count(transaction);
        }

        @org.neo4j.procedure.UserAggregationUpdate
        public void update(@org.neo4j.procedure.Name("value") long value) {
            if (value < 0) throw new IllegalStateException("fixture failure visible=" + Probe.count(transaction));
            failAtResult = value == 0;
            atUpdates += Probe.count(transaction);
        }

        @org.neo4j.procedure.UserAggregationResult
        public java.util.List<Long> result() {
            if (failAtResult) throw new IllegalStateException("fixture failure visible=" + Probe.count(transaction));
            return java.util.List.of(atCreation, atUpdates, Probe.count(transaction));
        }
    }

    private static void assertObservation(org.neo4j.driver.Record row, long visible) {
        assertEquals(visible, row.get("visible").asLong());
        assertEquals("worker", row.get("authenticating").asString());
        assertEquals("worker", row.get("executing").asString());
        assertFalse(row.get("authDisabled").asBoolean());
    }

    public static class Observation {
        public long visible;
        public String authenticating;
        public String executing;
        public boolean authDisabled;

        Observation(long visible, org.neo4j.internal.kernel.api.security.SecurityContext context) {
            this.visible = visible;
            authenticating = context.subject().authenticatedUser();
            executing = context.subject().executingUser();
            authDisabled = context.isAuthDisabled();
        }
    }

    public static class Probe {
        @org.neo4j.procedure.Context
        public org.neo4j.graphdb.Transaction tx;

        @org.neo4j.procedure.Context
        public org.neo4j.internal.kernel.api.security.SecurityContext context;

        @org.neo4j.procedure.Context
        public org.neo4j.graphdb.GraphDatabaseService database;

        @org.neo4j.procedure.Procedure(name = "probe.read", mode = org.neo4j.procedure.Mode.READ)
        public java.util.stream.Stream<Observation> read() {
            return java.util.stream.Stream.of(observation());
        }

        @org.neo4j.procedure.UserFunction(name = "probe.scalar")
        public long scalar() {
            return count(tx);
        }

        @org.neo4j.procedure.UserAggregationFunction(name = "probe.aggregate")
        public Aggregate aggregate() {
            return new Aggregate(tx);
        }

        @org.neo4j.procedure.Procedure(name = "probe.nested", mode = org.neo4j.procedure.Mode.READ)
        public java.util.stream.Stream<Nested> nested() {
            java.util.List<Long> counts;
            try (var result = tx.execute("UNWIND [1, 2] AS value RETURN probe.aggregate(value) AS counts")) {
                counts = ((java.util.List<?>) result.next().get("counts"))
                        .stream().map(value -> ((Number) value).longValue()).toList();
            }
            return java.util.stream.Stream.of(new Nested(counts, count(tx)));
        }

        @org.neo4j.procedure.UserFunction(name = "probe.fail")
        public long fail() {
            throw new IllegalStateException("fixture failure visible=" + count(tx));
        }

        @org.neo4j.procedure.Procedure(name = "probe.lazy", mode = org.neo4j.procedure.Mode.READ)
        public java.util.stream.Stream<Observation> lazy(@org.neo4j.procedure.Name("fail") boolean fail) {
            return java.util.stream.Stream.of(1, 2).map(value -> {
                if (fail && value == 2) throw new IllegalStateException("fixture failure visible=" + count(tx));
                return observation();
            });
        }

        @org.neo4j.procedure.Procedure(name = "probe.nestedFailure", mode = org.neo4j.procedure.Mode.READ)
        public java.util.stream.Stream<Observation> nestedFailure(@org.neo4j.procedure.Name("kind") String kind) {
            String query =
                    switch (kind) {
                        case "scalar" -> "RETURN probe.fail()";
                        case "lazy" -> "CALL probe.lazy(true)";
                        case "aggregate-update" -> "UNWIND [-1] AS value RETURN probe.aggregate(value)";
                        case "aggregate-result" -> "UNWIND [0] AS value RETURN probe.aggregate(value)";
                        default -> throw new IllegalArgumentException(kind);
                    };
            try (var result = tx.execute(query)) {
                while (result.hasNext()) result.next();
            }
            throw new IllegalStateException("Expected the controlled nested failure");
        }

        @org.neo4j.procedure.Procedure(name = "probe.convenience", mode = org.neo4j.procedure.Mode.READ)
        public java.util.stream.Stream<Convenience> convenience() {
            var observations = new java.util.ArrayList<java.util.Map<String, Object>>();
            try (var inner = database.beginTx()) {
                observations.add(innerObservation(inner));
            }
            try (var inner = database.beginTx(30, java.util.concurrent.TimeUnit.SECONDS)) {
                observations.add(innerObservation(inner));
            }
            observations.add(database.executeTransactionally(
                    "CALL probe.read()", java.util.Map.of(), result -> new java.util.HashMap<>(result.next())));
            return java.util.stream.Stream.of(new Convenience(observations));
        }

        private static java.util.Map<String, Object> innerObservation(org.neo4j.graphdb.Transaction inner) {
            try (var result = inner.execute("CALL probe.read()")) {
                return new java.util.HashMap<>(result.next());
            }
        }

        @org.neo4j.procedure.Procedure(name = "probe.convenienceWrite", mode = org.neo4j.procedure.Mode.WRITE)
        public void convenienceWrite() {
            database.executeTransactionally("CREATE ()");
        }

        private Observation observation() {
            var current = ((org.neo4j.kernel.impl.coreapi.InternalTransaction) tx).securityContext();
            if (!current.subject().authenticatedUser().equals(context.subject().authenticatedUser())
                    || !current.subject()
                            .executingUser()
                            .equals(context.subject().executingUser())
                    || current.isAuthDisabled()) {
                throw new IllegalStateException("Invocation identity differs from its injected native context");
            }
            return new Observation(count(tx), current);
        }

        static long count(org.neo4j.graphdb.Transaction transaction) {
            try (var nodes = transaction.getAllNodes()) {
                return nodes.stream().count();
            }
        }

        @org.neo4j.kernel.api.procedure.SystemProcedure
        @org.neo4j.procedure.Procedure(name = "probe.admin", mode = org.neo4j.procedure.Mode.DBMS)
        public void admin() {
            tx.execute("CREATE ROLE from_procedure").close();
        }
    }

    private static void denied(Session session, String query) {
        assertEquals(
                "Neo.ClientError.Security.Forbidden",
                assertThrows(ClientException.class, () -> session.run(query).consume())
                        .code());
    }

    private static final class Fixture implements AutoCloseable {
        final Neo4j server;
        final Driver admin;
        final Driver worker;
        final Session system;

        Fixture() {
            this(false);
        }

        Fixture(boolean unrestricted) {
            this(unrestricted, null);
        }

        /** @param logging the logging configuration of the server, or {@code null} for the default */
        Fixture(boolean unrestricted, Path logging) {
            server = ProcedureServers.start(builder -> {
                builder.withConfig(BoltConnector.enabled, true)
                        .withConfig(GraphDatabaseSettings.auth_enabled, true)
                        .withProcedure(Probe.class)
                        .withFunction(Probe.class)
                        .withAggregationFunction(Probe.class);
                if (unrestricted)
                    builder.withConfig(GraphDatabaseSettings.procedure_unrestricted, java.util.List.of("probe.*"));
                if (logging != null) builder.withConfig(GraphDatabaseSettings.server_logging_config_path, logging);
            });
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var initial = bootstrap.session(SessionConfig.forDatabase("system"))) {
                initial.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'admin-password-123'")
                        .consume();
            }
            admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "admin-password-123"));
            system = admin.session(SessionConfig.forDatabase("system"));
            try (var graph = admin.session(SessionConfig.forDatabase("neo4j"))) {
                graph.run("CREATE (:Secret {value: 7}), (:Secret {value: 11})").consume();
            }
            policy("CREATE USER worker SET PASSWORD 'worker-password-123' CHANGE NOT REQUIRED");
            policy("CREATE ROLE caller");
            policy("CREATE ROLE refusal");
            policy("GRANT ROLES caller, refusal TO worker");
            policy("REVOKE GRANT EXECUTE PROCEDURE * ON DBMS FROM PUBLIC");
            policy("REVOKE GRANT EXECUTE FUNCTION * ON DBMS FROM PUBLIC");
            worker = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("worker", "worker-password-123"));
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

        String setting() {
            try (var graph = admin.session(SessionConfig.forDatabase("neo4j"))) {
                return graph.run("SHOW SETTINGS 'db.logs.query.enabled' YIELD value RETURN value")
                        .single()
                        .get("value")
                        .asString();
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
