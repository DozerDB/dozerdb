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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.dozerdb.security.SecurityLogFile;
import org.dozerdb.security.SecurityMigration.Barrier;
import org.dozerdb.security.SecurityMigration.Phase;
import org.dozerdb.test.WaitLimit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.collection.Dependencies;
import org.neo4j.configuration.Config;
import org.neo4j.configuration.DozerDbSettings;
import org.neo4j.configuration.GraphDatabaseInternalSettings;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.configuration.connectors.BoltConnector;
import org.neo4j.configuration.ssl.SslPolicyConfig;
import org.neo4j.configuration.ssl.SslPolicyScope;
import org.neo4j.dbms.api.DatabaseManagementService;
import org.neo4j.dbms.systemgraph.SecurityGraphDbmsModel;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Session;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.exceptions.AuthenticationException;
import org.neo4j.driver.exceptions.ClientException;
import org.neo4j.driver.exceptions.Neo4jException;
import org.neo4j.graphdb.Label;
import org.neo4j.graphdb.Relationship;
import org.neo4j.graphdb.facade.ExternalDependencies;
import org.neo4j.graphdb.facade.GraphDatabaseDependencies;
import org.neo4j.harness.DozerDbBuilders;
import org.neo4j.harness.Neo4j;
import org.neo4j.harness.Neo4jBuilder;
import org.neo4j.harness.internal.DozerDbInProcessNeo4jBuilder;

/**
 * Explicit migration of an existing (Community-backed, broad-access) installation into enforced native roles in the
 * hardened profile: no existing account gains or keeps authority without an operator-reviewed disposition. Legacy
 * stores are produced by the real server with authentication disabled, which is how a pre-security DozerDB system
 * graph looks to this binary: native users without any DozerDB policy.
 */
class NativeRoleMigrationIntegrationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String REQUIRED = "Explicit native user-to-role migration is required";

    /** Legacy identities and their native passwords, created through a real client on the legacy server. */
    private static final Map<String, String> LEGACY = new TreeMap<>(Map.of(
            "alice", "alice-legacy-password-1",
            "bob", "bob-legacy-password-1",
            "carol", "carol-legacy-password-1",
            "dave", "dave-legacy-password-1",
            "erin", "erin-legacy-password-1"));

    private static void legacyStore(Path data) {
        try (var server = DozerDbBuilders.newInProcessBuilder()
                        .withDisabledServer()
                        .withConfig(GraphDatabaseSettings.data_directory, data)
                        .build();
                var legacy = GraphDatabase.driver(server.boltURI(), AuthTokens.none());
                var system = legacy.session(SessionConfig.forDatabase("system"));
                var graph = legacy.session(SessionConfig.forDatabase("neo4j"))) {
            for (var user : LEGACY.entrySet())
                system.run(
                                "CREATE USER $name SET PASSWORD $password CHANGE "
                                        + (user.getKey().equals("erin") ? "REQUIRED" : "NOT REQUIRED"),
                                Map.of("name", user.getKey(), "password", user.getValue()))
                        .consume();
            graph.run("CREATE (:Legacy {value: 7, edited: false})").consume();
        }
    }

    /**
     * The hardened profile, in which an existing installation is converted only by a reviewed plan: its only client
     * connector is Bolt with required TLS, on the certificate the harness creates.
     */
    private static Neo4jBuilder hardened(Neo4jBuilder builder, Path data) {
        return builder.withDisabledServer()
                .withConfig(GraphDatabaseSettings.data_directory, data)
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(DozerDbSettings.security_hardened, true)
                .withConfig(GraphDatabaseSettings.routing_enabled, false)
                .withConfig(BoltConnector.enable_discovery, false)
                .withConfig(GraphDatabaseInternalSettings.enable_aura_profile, false)
                .withConfig(BoltConnector.enabled, true)
                .withConfig(BoltConnector.encryption_level, BoltConnector.EncryptionLevel.REQUIRED)
                .withConfig(SslPolicyConfig.forScope(SslPolicyScope.BOLT).trust_expired, false)
                .withConfig(SslPolicyConfig.forScope(SslPolicyScope.HTTPS).trust_expired, false)
                .withConfig(GraphDatabaseSettings.allow_file_urls, false);
    }

    private static Neo4j secured(Path data) {
        return hardened(DozerDbBuilders.newInProcessBuilder(), data).build();
    }

    /** The secured server with its security log written to the files of {@code log}. */
    private static Neo4j secured(Path data, SecurityLogFile log) {
        return hardened(DozerDbBuilders.newInProcessBuilder(), data)
                .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                .build();
    }

    /** The migration events among the committed policy changes of {@code log}, in the order written. */
    private static List<Map<String, Object>> migrationEvents(SecurityLogFile log) throws Exception {
        return log.policyEvents().stream()
                .filter(event -> ((String) event.get("action")).startsWith("MIGRATE"))
                .toList();
    }

    private static String refusal(Path data) {
        var failure = assertThrows(RuntimeException.class, () -> {
            try (var ignored = secured(data)) {
                fail("An unmigrated installation must not admit workloads");
            }
        });
        var messages = new StringBuilder();
        for (Throwable cause = failure; cause != null; cause = cause.getCause())
            messages.append(cause.getMessage()).append('\n');
        return messages.toString();
    }

    private static JsonNode report(Path data) throws Exception {
        return JSON.readTree(
                data.resolve("dbms").resolve("dozerdb-security-preflight.json").toFile());
    }

    /** Persisted-state supplement: the legacy store is inspected through an auth-disabled local embedded API. */
    private static Map<String, Object> legacyState(Path data) {
        try (var server = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.data_directory, data)
                .build()) {
            try (var tx = server.databaseManagementService().database("system").beginTx()) {
                var state = new LinkedHashMap<String, Object>();
                state.put("policy", tx.findNode(Label.label("DozerSecurityPolicy"), "id", "native"));
                state.put(
                        "roles",
                        tx.findNodes(Label.label("DozerSecurityRole")).stream().count());
                var users = new TreeMap<String, String>();
                var suspended = new TreeMap<String, Boolean>();
                tx.findNodes(Label.label("User")).forEachRemaining(user -> {
                    users.put((String) user.getProperty("name"), (String) user.getProperty("id"));
                    suspended.put((String) user.getProperty("name"), (Boolean) user.getProperty("suspended", false));
                });
                state.put("users", users);
                state.put("suspended", suspended);
                return state;
            }
        }
    }

    @Test
    void preflightReportsEveryIdentityAndRecoveryPrerequisitesWithoutConverting(@TempDir Path data) throws Exception {
        legacyStore(data);
        var before = legacyState(data);

        var message = refusal(data);
        assertTrue(message.contains(REQUIRED), message);
        assertTrue(message.contains("dozerdb-security-preflight.json"), message);
        assertTrue(message.contains("dozerdb-security-migration.json"), message);

        var report = report(data);
        assertEquals("dozerdb-security-preflight/1", report.get("format").asText());
        assertFalse(report.get("installation").asText().isBlank());
        assertEquals(64, report.get("inventory").asText().length());
        var identities = new TreeMap<String, JsonNode>();
        report.get("identities")
                .forEach(identity -> identities.put(identity.get("name").asText(), identity));
        // The server's default administrator is a legacy identity too; it needs its own reviewed disposition.
        var expected = new TreeSet<>(LEGACY.keySet());
        expected.add("neo4j");
        assertEquals(expected, identities.keySet());
        assertTrue(identities.get("neo4j").get("passwordChangeRequired").asBoolean());
        @SuppressWarnings("unchecked")
        var ids = (Map<String, String>) before.get("users");
        for (var name : LEGACY.keySet()) {
            var identity = identities.get(name);
            assertEquals(ids.get(name), identity.get("id").asText(), name);
            assertEquals("FULL", identity.get("currentAuthority").asText(), name);
            assertTrue(identity.get("nativeCredential").asBoolean(), name);
            assertFalse(identity.get("suspended").asBoolean(), name);
            assertEquals(
                    name.equals("erin"), identity.get("passwordChangeRequired").asBoolean(), name);
            assertTrue(identity.get("eligibleRecoveryAdministrator").asBoolean(), name);
        }
        assertEquals(0, report.get("incompatible").size());
        assertTrue(report.get("recoveryPrerequisites").size() > 0);
        // The template forces an explicit review of every identity; it is not an applicable mapping.
        var template = report.get("planTemplate");
        assertEquals("dozerdb-security-migration/1", template.get("format").asText());
        assertEquals(report.get("installation"), template.get("installation"));
        assertEquals(report.get("inventory"), template.get("inventory"));
        for (var name : expected)
            assertEquals(
                    "REVIEW_REQUIRED",
                    template.get("identities").get(name).get("disposition").asText());
        // No password, hash or other credential material enters the report.
        var text = Files.readString(data.resolve("dbms").resolve("dozerdb-security-preflight.json"));
        for (var password : LEGACY.values()) assertFalse(text.contains(password));
        assertFalse(text.contains("credentials"));

        // Preflight is read-only and repeatable: the same inventory and an unchanged legacy store.
        refusal(data);
        assertEquals(report.get("inventory"), report(data).get("inventory"));
        var after = legacyState(data);
        assertNull(after.get("policy"));
        assertEquals(0L, after.get("roles"));
        assertEquals(before.get("users"), after.get("users"));
        assertEquals(before.get("suspended"), after.get("suspended"));
    }

    private static Map<String, Object> reviewedPlan(JsonNode report) {
        var identities = new LinkedHashMap<String, Object>();
        identities.put("alice", Map.of("roles", List.of("admin")));
        identities.put("bob", Map.of("roles", List.of("reader")));
        identities.put("carol", Map.of("disposition", "PUBLIC_ONLY"));
        identities.put("dave", Map.of("disposition", "SUSPENDED"));
        identities.put("erin", Map.of("roles", List.of("editor")));
        identities.put("neo4j", Map.of("disposition", "SUSPENDED"));
        var plan = new LinkedHashMap<String, Object>();
        plan.put("format", "dozerdb-security-migration/1");
        plan.put("installation", report.get("installation").asText());
        plan.put("inventory", report.get("inventory").asText());
        plan.put("recoveryAdministrator", "alice");
        plan.put("identities", identities);
        return plan;
    }

    private static void writePlan(Path data, Object plan) throws Exception {
        var file = data.resolve("dbms").resolve("dozerdb-security-migration.json");
        if (plan instanceof String text) Files.writeString(file, text);
        else JSON.writerWithDefaultPrettyPrinter().writeValue(file.toFile(), plan);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> identities(Map<String, Object> plan) {
        return (Map<String, Object>) plan.get("identities");
    }

    @Test
    void incompleteStaleWrongInstallationAndAdministratorlessPlansAreRefusedWithoutConverting(@TempDir Path data)
            throws Exception {
        legacyStore(data);
        var before = legacyState(data);
        refusal(data);
        var report = report(data);
        var variants = new LinkedHashMap<String, Consumer<Map<String, Object>>>();
        variants.put(
                "identity 'carol' has no disposition", plan -> identities(plan).remove("carol"));
        variants.put(
                "unknown identity 'mallory'",
                plan -> identities(plan).put("mallory", Map.of("roles", List.of("admin"))));
        variants.put(
                "identity 'carol' has no reviewed disposition",
                plan -> identities(plan).put("carol", Map.of("disposition", "REVIEW_REQUIRED")));
        variants.put(
                "identity 'bob' names an unsupported role 'superuser'",
                plan -> identities(plan).put("bob", Map.of("roles", List.of("superuser"))));
        variants.put(
                "identity 'bob' needs exactly one of 'roles' or 'disposition'",
                plan -> identities(plan).put("bob", Map.of("roles", List.of("reader"), "disposition", "PUBLIC_ONLY")));
        variants.put(
                "the plan was prepared for a different installation",
                plan -> plan.put("installation", "00000000-0000-0000-0000-000000000000"));
        variants.put("stale inventory", plan -> plan.put("inventory", "0".repeat(64)));
        variants.put(
                "recoveryAdministrator must name an identity in the inventory",
                plan -> plan.remove("recoveryAdministrator"));
        variants.put(
                "recoveryAdministrator must be mapped to the admin role",
                plan -> identities(plan).put("alice", Map.of("roles", List.of("reader"))));
        variants.put("format must be", plan -> plan.put("format", "dozerdb-security-migration/0"));
        for (var variant : variants.entrySet()) {
            var plan = reviewedPlan(report);
            variant.getValue().accept(plan);
            writePlan(data, plan);
            var message = refusal(data);
            assertTrue(message.contains(REQUIRED), variant.getKey() + ": " + message);
            assertTrue(message.contains(variant.getKey()), variant.getKey() + ": " + message);
        }
        writePlan(data, "{\"format\": \"dozerdb-security-migration/1\", \"format\": \"dozerdb-security-migration/1\"}");
        assertTrue(refusal(data).contains("duplicate keys"));
        // A repeated key at any depth is refused: a reviewer must never approve one entry while another applies.
        var reviewed = JSON.writeValueAsString(reviewedPlan(report));
        for (var duplicated : List.of(
                reviewed.replace(
                        "\"bob\":{\"roles\":[\"reader\"]}",
                        "\"bob\":{\"roles\":[\"reader\"]},\"bob\":{\"roles\":[\"admin\"]}"),
                reviewed.replace("\"roles\":[\"reader\"]", "\"roles\":[\"reader\"],\"roles\":[\"admin\"]"),
                reviewed.replace(
                        "\"disposition\":\"SUSPENDED\"",
                        "\"disposition\":\"SUSPENDED\",\"disposition\":\"PUBLIC_ONLY\""))) {
            assertFalse(duplicated.equals(reviewed), duplicated);
            writePlan(data, duplicated);
            var message = refusal(data);
            assertTrue(message.contains("duplicate keys"), duplicated + ": " + message);
        }

        // A concurrent identity change after the review makes the reviewed plan stale.
        try (var server = DozerDbBuilders.newInProcessBuilder()
                        .withDisabledServer()
                        .withConfig(GraphDatabaseSettings.data_directory, data)
                        .build();
                var legacy = GraphDatabase.driver(server.boltURI(), AuthTokens.none());
                var system = legacy.session(SessionConfig.forDatabase("system"))) {
            system.run("CREATE USER frank SET PASSWORD 'frank-legacy-password-1' CHANGE NOT REQUIRED")
                    .consume();
        }
        writePlan(data, reviewedPlan(report));
        var stale = refusal(data);
        assertTrue(stale.contains("stale inventory"), stale);
        assertTrue(stale.contains("identity 'frank' has no disposition"), stale);

        var after = legacyState(data);
        assertNull(after.get("policy"));
        assertEquals(0L, after.get("roles"));
        @SuppressWarnings("unchecked")
        var users = new TreeMap<>((Map<String, String>) after.get("users"));
        users.remove("frank");
        assertEquals(before.get("users"), users);
        assertFalse(((Map<String, Boolean>) after.get("suspended")).get("dave"));
    }

    private static Driver login(Neo4j server, String user, String password) {
        return GraphDatabase.driver(
                server.boltURI().toString().replaceFirst("^bolt:", "bolt+ssc:"), AuthTokens.basic(user, password));
    }

    private static String code(Runnable action) {
        return assertThrows(Neo4jException.class, action::run).code();
    }

    private static long count(Session session, String query) {
        return session.run(query).single().get(0).asLong();
    }

    @Test
    void reviewedPlanConvertsExactlyWithoutPromotionAndPreservesNativeCredentials(
            @TempDir Path data, @TempDir Path logs) throws Exception {
        legacyStore(data);
        @SuppressWarnings("unchecked")
        var ids = (Map<String, String>) legacyState(data).get("users");
        refusal(data);
        var report = report(data);
        writePlan(data, reviewedPlan(report));
        var log = SecurityLogFile.in(logs);
        var forbidden = "Neo.ClientError.Security.Forbidden";
        String erinPassword = LEGACY.get("erin");
        List<String> eventIds = null;
        for (int restart = 0; restart < 2; restart++) {
            try (var server = secured(data, log)) {
                try (var alice = login(server, "alice", LEGACY.get("alice"));
                        var system = alice.session(SessionConfig.forDatabase("system"));
                        var graph = alice.session(SessionConfig.forDatabase("neo4j"))) {
                    var members = new TreeSet<String>(
                            system.run("SHOW POPULATED ROLES WITH USERS YIELD role, member WHERE role <> 'PUBLIC'"
                                            + " RETURN role + '/' + member AS membership")
                                    .list(row -> row.get("membership").asString()));
                    assertEquals(new TreeSet<>(List.of("admin/alice", "editor/erin", "reader/bob")), members);
                    var suspended = new TreeMap<String, Boolean>();
                    system.run("SHOW USERS YIELD user, suspended")
                            .forEachRemaining(row -> suspended.put(
                                    row.get("user").asString(),
                                    row.get("suspended").asBoolean()));
                    assertEquals(
                            new TreeMap<>(Map.of(
                                    "alice", false, "bob", false, "carol", false, "dave", true, "erin", false, "neo4j",
                                    true)),
                            suspended);
                    // The first start writes only the conversion's events: no stray event can pass as migration.
                    if (restart == 0) assertEquals(7, log.policyEvents().size());
                    // Nothing is written again at a later start: the same seven events, each once.
                    var evidence = migrationEvents(log);
                    assertEquals(7, evidence.size());
                    for (int i = 0; i < 6; i++) {
                        var event = evidence.get(i);
                        assertEquals(i + 1L, ((Number) event.get("policyRevision")).longValue());
                        assertEquals("MIGRATE_USER", event.get("action"));
                        assertEquals("local-migration", event.get("actor"));
                    }
                    assertEquals("MIGRATE_POLICY", evidence.get(6).get("action"));
                    assertEquals(7L, ((Number) evidence.get(6).get("policyRevision")).longValue());
                    assertEquals(List.of(ids.get("alice")), evidence.get(6).get("targets"));
                    var recorded = new TreeSet<String>();
                    for (var event : evidence) {
                        assertEquals("local-migration", event.get("provider"));
                        assertEquals("EXPLICIT_MIGRATION", event.get("reason"));
                        assertEquals("COMMITTED", event.get("outcome"));
                        for (var target : (List<?>) event.get("targets")) recorded.add((String) target);
                    }
                    assertTrue(recorded.containsAll(ids.values()), "Stable principal IDs are preserved");
                    var text = evidence.toString();
                    for (var password : LEGACY.values()) assertFalse(text.contains(password));
                    var current = evidence.stream()
                            .map(event -> (String) event.get("eventId"))
                            .toList();
                    assertEquals(7, new TreeSet<>(current).size());
                    if (eventIds != null) assertEquals(eventIds, current);
                    eventIds = current;
                    if (restart == 0) {
                        var written = log.text() + log.entries();
                        for (var password : LEGACY.values()) assertFalse(written.contains(password));
                    }
                    graph.run("MERGE (:Migrated)").consume();
                }
                try (var bob = login(server, "bob", LEGACY.get("bob"));
                        var graph = bob.session(SessionConfig.forDatabase("neo4j"));
                        var system = bob.session(SessionConfig.forDatabase("system"))) {
                    assertEquals(
                            7,
                            graph.run("MATCH (n:Legacy) RETURN n.value AS value")
                                    .single()
                                    .get(0)
                                    .asInt());
                    assertEquals(
                            forbidden,
                            code(() -> graph.run("CREATE (:Intrusion)").consume()));
                    assertEquals(
                            forbidden,
                            code(() -> system.run("GRANT ROLE admin TO bob").consume()));
                    assertEquals(
                            forbidden,
                            code(() -> system.run("CREATE USER intruder SET PASSWORD 'intruder-password-1'")
                                    .consume()));
                }
                if (restart == 0) {
                    try (var erin = login(server, "erin", erinPassword);
                            var graph = erin.session(SessionConfig.forDatabase("neo4j"));
                            var system = erin.session(SessionConfig.forDatabase("system"))) {
                        // The legacy password-change requirement is preserved, not reset by conversion.
                        assertThrows(
                                ClientException.class,
                                () -> graph.run("MATCH (n) RETURN count(n)").consume());
                        system.run(
                                        "ALTER CURRENT USER SET PASSWORD FROM $old TO $new",
                                        Map.of("old", erinPassword, "new", "erin-rotated-password-2"))
                                .consume();
                    }
                    erinPassword = "erin-rotated-password-2";
                }
                try (var erin = login(server, "erin", erinPassword);
                        var graph = erin.session(SessionConfig.forDatabase("neo4j"))) {
                    graph.run("MATCH (n:Legacy) SET n.edited = true").consume();
                    assertEquals(
                            forbidden,
                            code(() -> graph.run("CREATE INDEX migrated_index FOR (n:Legacy) ON (n.value)")
                                    .consume()));
                }
                try (var carol = login(server, "carol", LEGACY.get("carol"));
                        var graph = carol.session(SessionConfig.forDatabase("neo4j"))) {
                    assertEquals(0, count(graph, "MATCH (n) RETURN count(n)"));
                    assertEquals(
                            forbidden,
                            code(() -> graph.run("CREATE (:Intrusion)").consume()));
                }
                try (var dave = login(server, "dave", LEGACY.get("dave"))) {
                    assertThrows(AuthenticationException.class, dave::verifyConnectivity);
                }
                try (var anonymous = GraphDatabase.driver(
                        server.boltURI().toString().replaceFirst("^bolt:", "bolt+ssc:"), AuthTokens.none())) {
                    assertThrows(AuthenticationException.class, anonymous::verifyConnectivity);
                }
            }
        }

        // The retained plan is an upgrade input only: editing it cannot change converted policy.
        var escalated = reviewedPlan(report);
        identities(escalated).put("bob", Map.of("roles", List.of("admin")));
        writePlan(data, escalated);
        try (var server = secured(data, log)) {
            try (var bob = login(server, "bob", LEGACY.get("bob"));
                    var system = bob.session(SessionConfig.forDatabase("system"))) {
                assertEquals(
                        forbidden,
                        code(() ->
                                system.run("ALTER USER dave SET STATUS ACTIVE").consume()));
            }
            // Protected recovery: the reviewed recovery administrator authenticates natively and repairs access.
            try (var alice = login(server, "alice", LEGACY.get("alice"));
                    var system = alice.session(SessionConfig.forDatabase("system"))) {
                assertEquals(7, migrationEvents(log).size());
                system.run("ALTER USER dave SET STATUS ACTIVE").consume();
                system.run("GRANT ROLE reader TO carol").consume();
            }
            try (var dave = login(server, "dave", LEGACY.get("dave"));
                    var graph = dave.session(SessionConfig.forDatabase("neo4j"))) {
                assertEquals(0, count(graph, "MATCH (n) RETURN count(n)"));
            }
            try (var carol = login(server, "carol", LEGACY.get("carol"));
                    var graph = carol.session(SessionConfig.forDatabase("neo4j"))) {
                assertEquals(1, count(graph, "MATCH (n:Legacy) RETURN count(n)"));
            }
        }
    }

    private static Neo4j secured(Path data, Barrier barrier, Path logging) {
        return hardened(
                        new DozerDbInProcessNeo4jBuilder() {
                            @Override
                            protected DatabaseManagementService createNeo(
                                    Config config, ExternalDependencies dependencies) {
                                var extra = dependencies.dependencies() == null
                                        ? new Dependencies()
                                        : new Dependencies(dependencies.dependencies());
                                extra.satisfyDependency(barrier);
                                return super.createNeo(
                                        config,
                                        GraphDatabaseDependencies.newDependencies(dependencies)
                                                .dependencies(extra));
                            }
                        },
                        data)
                .withConfig(GraphDatabaseSettings.server_logging_config_path, logging)
                .build();
    }

    private static Path preparedPlan(Path data) throws Exception {
        legacyStore(data);
        refusal(data);
        writePlan(data, reviewedPlan(report(data)));
        return data;
    }

    /**
     * The converted state observed through the recovery administrator's real native login, and the conversion's
     * events written once to the security log of every start of this store.
     */
    private static void assertConvertedOnce(Neo4j server, SecurityLogFile log) throws Exception {
        try (var alice = login(server, "alice", LEGACY.get("alice"));
                var system = alice.session(SessionConfig.forDatabase("system"))) {
            assertEquals(
                    List.of(
                            "MIGRATE_USER",
                            "MIGRATE_USER",
                            "MIGRATE_USER",
                            "MIGRATE_USER",
                            "MIGRATE_USER",
                            "MIGRATE_USER",
                            "MIGRATE_POLICY"),
                    log.policyEvents().stream()
                            .map(event -> event.get("action"))
                            .toList());
            assertEquals(
                    List.of("admin/alice", "editor/erin", "reader/bob"),
                    system.run("SHOW POPULATED ROLES WITH USERS YIELD role, member WHERE role <> 'PUBLIC'"
                                    + " RETURN role + '/' + member AS membership ORDER BY membership")
                            .list(row -> row.get("membership").asString()));
            assertTrue(system.run("SHOW USERS YIELD user, suspended WHERE user = 'dave' RETURN suspended")
                    .single()
                    .get(0)
                    .asBoolean());
        }
    }

    private static void assertStillLegacy(Path data, Map<String, Object> before) {
        var state = legacyState(data);
        assertNull(state.get("policy"));
        assertEquals(0L, state.get("roles"));
        assertEquals(before.get("users"), state.get("users"));
        assertEquals(before.get("suspended"), state.get("suspended"));
    }

    @Test
    void failureBeforeCommitLeavesTheLegacyStateAndARetryConvertsOnce(@TempDir Path data, @TempDir Path logs)
            throws Exception {
        preparedPlan(data);
        var log = SecurityLogFile.in(logs);
        var before = legacyState(data);
        var reached = new CopyOnWriteArrayList<Phase>();
        var failure = assertThrows(RuntimeException.class, () -> {
            try (var ignored = secured(
                    data,
                    phase -> {
                        reached.add(phase);
                        throw new IllegalStateException("injected interruption at " + phase);
                    },
                    log.configuration())) {
                fail("An interrupted conversion must not admit workloads");
            }
        });
        var messages = new StringBuilder();
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) messages.append(cause.getMessage());
        assertTrue(messages.toString().contains("injected interruption at STAGED"), messages.toString());
        assertEquals(List.of(Phase.STAGED), reached);
        assertStillLegacy(data, before);
        assertEquals(List.of(), log.policyEvents());

        reached.clear();
        try (var server = secured(data, reached::add, log.configuration())) {
            assertEquals(List.of(Phase.STAGED, Phase.COMMITTED), reached);
            assertConvertedOnce(server, log);
        }
        reached.clear();
        try (var server = secured(data, reached::add, log.configuration())) {
            assertEquals(List.of(), reached);
            assertConvertedOnce(server, log);
        }
    }

    @Test
    void failureAfterCommitIsRecoveredFromDurableStateWithoutRepeatingChanges(@TempDir Path data, @TempDir Path logs)
            throws Exception {
        preparedPlan(data);
        var log = SecurityLogFile.in(logs);
        assertThrows(RuntimeException.class, () -> {
            try (var ignored = secured(
                    data,
                    phase -> {
                        if (phase == Phase.COMMITTED)
                            throw new IllegalStateException("injected interruption after commit");
                    },
                    log.configuration())) {
                fail("Startup was interrupted after the conversion commit");
            }
        });
        var reached = new CopyOnWriteArrayList<Phase>();
        for (int restart = 0; restart < 2; restart++)
            try (var server = secured(data, reached::add, log.configuration())) {
                assertConvertedOnce(server, log);
            }
        assertEquals(List.of(), reached);
    }

    @Test
    void abruptProcessCrashBeforeCommitConvertsExactlyOnceOnRetry(@TempDir Path home) throws Exception {
        crashRecovery(home, Phase.STAGED, 71);
    }

    @Test
    void abruptProcessCrashAfterCommitRecoversWithoutRepeatingChanges(@TempDir Path home) throws Exception {
        crashRecovery(home, Phase.COMMITTED, 72);
    }

    private static void crashRecovery(Path home, Phase phase, int code) throws Exception {
        var data = preparedPlan(home.resolve("data"));
        // The child and the retries append to the same security log, as restarts of one installation do.
        var log = SecurityLogFile.in(home.resolve("logs"));
        var output = home.resolve("child.log");
        var child = new ProcessBuilder(WaitLimit.childJvm(
                        "-Xmx512m",
                        "--add-opens=java.base/java.nio=ALL-UNNAMED",
                        "-cp",
                        System.getProperty("java.class.path"),
                        CrashProcess.class.getName(),
                        data.toString(),
                        phase.name(),
                        Integer.toString(code),
                        log.configuration().toString()))
                .redirectErrorStream(true)
                .redirectOutput(output.toFile())
                .start();
        try {
            assertTrue(child.waitFor(3 * WaitLimit.SECONDS, TimeUnit.SECONDS), "Child did not reach " + phase);
            assertEquals(code, child.exitValue(), Files.readString(output));
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                child.waitFor();
            }
        }
        var reached = new CopyOnWriteArrayList<Phase>();
        for (int restart = 0; restart < 2; restart++)
            try (var server = secured(data, reached::add, log.configuration())) {
                assertConvertedOnce(server, log);
            }
        // Only a crash before commit leaves conversion work for the retry; it is then applied exactly once.
        assertEquals(phase == Phase.STAGED ? List.of(Phase.STAGED, Phase.COMMITTED) : List.of(), reached);
    }

    /** Separate real DBMS process; halt skips shutdown and checkpoint hooks at the selected conversion boundary. */
    public static final class CrashProcess {
        public static void main(String[] arguments) {
            var phase = Phase.valueOf(arguments[1]);
            int code = Integer.parseInt(arguments[2]);
            try (var ignored = secured(
                    Path.of(arguments[0]),
                    reached -> {
                        if (reached == phase) Runtime.getRuntime().halt(code);
                    },
                    Path.of(arguments[3]))) {
                Runtime.getRuntime().halt(3);
            }
        }
    }

    @Test
    void freshInstallationBootstrapsItsAdministratorAndIgnoresMigrationPlans(@TempDir Path data, @TempDir Path logs)
            throws Exception {
        Files.createDirectories(data.resolve("dbms"));
        var log = SecurityLogFile.in(logs);
        writePlan(
                data,
                Map.of(
                        "format", "dozerdb-security-migration/1",
                        "installation", "unrelated",
                        "inventory", "0".repeat(64),
                        "recoveryAdministrator", "neo4j",
                        "identities", Map.of("neo4j", Map.of("roles", List.of("admin")))));
        for (int restart = 0; restart < 2; restart++)
            try (var server = secured(data, log)) {
                if (restart == 0)
                    try (var bootstrap = login(server, "neo4j", "neo4j");
                            var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
                        system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'fresh-admin-password-1'")
                                .consume();
                    }
                try (var admin = login(server, "neo4j", "fresh-admin-password-1");
                        var system = admin.session(SessionConfig.forDatabase("system"))) {
                    var actions = log.policyEvents();
                    assertEquals("BOOTSTRAP", actions.get(0).get("action"));
                    assertEquals("local-bootstrap", actions.get(0).get("actor"));
                    assertTrue(actions.stream().noneMatch(event -> ((String) event.get("action")).contains("MIGRATE")));
                    assertTrue(system.run("SHOW POPULATED ROLES WITH USERS YIELD role, member WHERE role = 'admin'"
                                    + " RETURN member")
                            .list(row -> row.get("member").asString())
                            .equals(List.of("neo4j")));
                }
            }
        assertFalse(Files.exists(data.resolve("dbms").resolve("dozerdb-security-preflight.json")));
    }

    @Test
    void storedEnterprisePolicyIsRefusedWhileReplayedPolicyCommandsKeepDenials(@TempDir Path data) throws Exception {
        legacyStore(data);
        // Persisted-state supplement: role records in Community's public security graph model, as a store carrying
        // another edition's stored policy would have them.
        try (var server = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.data_directory, data)
                .build()) {
            try (var tx = server.databaseManagementService().database("system").beginTx()) {
                var role = tx.createNode(SecurityGraphDbmsModel.ROLE_LABEL);
                role.setProperty("name", "imported");
                tx.findNode(Label.label("User"), "name", "alice")
                        .createRelationshipTo(role, SecurityGraphDbmsModel.HAS_ROLE_TYPE);
                tx.commit();
            }
        }
        refusal(data);
        var report = report(data);
        assertEquals(1, report.get("incompatible").size());
        assertTrue(report.get("incompatible").get(0).asText().contains("stored role and privilege policy"));
        writePlan(data, reviewedPlan(report));
        var refused = refusal(data);
        assertTrue(refused.contains("incompatible state: stored role and privilege policy"), refused);
        var state = legacyState(data);
        assertNull(state.get("policy"));
        assertEquals(0L, state.get("roles"));

        // The operator removes the stored policy and migrates; the exported policy is replayed as commands.
        try (var server = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.data_directory, data)
                .build()) {
            try (var tx = server.databaseManagementService().database("system").beginTx()) {
                var roles =
                        tx.findNodes(SecurityGraphDbmsModel.ROLE_LABEL).stream().toList();
                for (var role : roles) {
                    role.getRelationships().forEach(Relationship::delete);
                    role.delete();
                }
                tx.commit();
            }
        }
        refusal(data);
        writePlan(data, reviewedPlan(report(data)));
        try (var server = secured(data)) {
            try (var alice = login(server, "alice", LEGACY.get("alice"));
                    var system = alice.session(SessionConfig.forDatabase("system"))) {
                for (var command : List.of(
                        "CREATE ROLE importer",
                        "GRANT MATCH {*} ON GRAPH * NODES * TO importer",
                        "DENY READ {value} ON GRAPH * NODES Legacy TO importer",
                        "GRANT ROLE importer TO carol")) system.run(command).consume();
                assertThrows(
                        ClientException.class,
                        () -> system.run("GRANT IMPERSONATE (*) ON DBMS TO importer")
                                .consume());
            }
            try (var carol = login(server, "carol", LEGACY.get("carol"));
                    var graph = carol.session(SessionConfig.forDatabase("neo4j"))) {
                var row = graph.run("MATCH (n:Legacy) RETURN n.value AS value").single();
                assertTrue(row.get("value").isNull(), "The replayed deny withholds the property");
            }
        }
    }
}
