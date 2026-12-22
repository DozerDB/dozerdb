/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.dozerdb.security;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.SignedJWT;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.dozerdb.test.Rerun;
import org.dozerdb.test.WaitLimit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.driver.AuthTokenAndExpiration;
import org.neo4j.driver.AuthTokenManagers;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.exceptions.Neo4jException;
import org.neo4j.harness.Neo4j;

/**
 * Token expiry, renewal and signing-key lifecycle through real Bolt clients against the real kernel, policy store
 * and provider. Keys, tokens and the provider are test-only.
 */
class OidcLifecycleIntegrationTest {
    private static final String ADMIN_PASSWORD = "lifecycle-admin-canary-123";
    private static final String TOKEN_EXPIRED = "Neo.ClientError.Security.TokenExpired";
    private static final String UNAUTHORIZED = "Neo.ClientError.Security.Unauthorized";

    private static void administrator(Neo4j server, String... statements) {
        try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
            system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO '" + ADMIN_PASSWORD + "'")
                    .consume();
        }
        try (var admin = admin(server);
                var system = admin.session(SessionConfig.forDatabase("system"))) {
            for (var statement : statements) system.run(statement).consume();
        }
    }

    private static Driver admin(Neo4j server) {
        return GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", ADMIN_PASSWORD));
    }

    private static long count(Neo4j server, String label) {
        try (var admin = admin(server);
                var session = admin.session(SessionConfig.forDatabase("neo4j"))) {
            return session.run("MATCH (n:" + label + ") RETURN count(n) AS n")
                    .single()
                    .get("n")
                    .asLong();
        }
    }

    private static final String[] WRITER = {
        "CREATE ROLE lifecycle_writer",
        "GRANT ACCESS ON DATABASE neo4j TO lifecycle_writer",
        "GRANT MATCH {*} ON GRAPH neo4j TO lifecycle_writer",
        "GRANT WRITE ON GRAPH neo4j TO lifecycle_writer"
    };

    /** Labels exist beforehand: the external roles here have no token-creation right. */
    private static void labels(Neo4j server, String... labels) {
        try (var admin = admin(server);
                var session = admin.session(SessionConfig.forDatabase("neo4j"))) {
            for (var label : labels)
                session.run("CREATE (n:" + label + ") DELETE n").consume();
        }
    }

    private static void awaitAfter(Instant instant) throws InterruptedException {
        while (!Instant.now().isAfter(instant)) Thread.sleep(25);
    }

    private static List<JsonNode> events(Path log, String action, String reason) throws Exception {
        var mapper = new ObjectMapper();
        var matched = new ArrayList<JsonNode>();
        if (Files.exists(log))
            for (var line : Files.readAllLines(log)) {
                if (line.isBlank()) continue;
                var fields = mapper.readTree(line).path("dozerdb");
                if (fields.path("action").asText().equals(action)
                        && fields.path("reason").asText().equals(reason)) matched.add(fields);
            }
        return matched;
    }

    /** Events are delivered asynchronously: wait up to the {@link WaitLimit} for at least one. */
    private static JsonNode event(Path log, String action, String reason) throws Exception {
        var found = new ArrayList<JsonNode>();
        WaitLimit.until("a " + action + " " + reason + " event is written", () -> {
            found.clear();
            found.addAll(events(log, action, reason));
            return !found.isEmpty();
        });
        return found.get(0);
    }

    /** Waits up to the {@link WaitLimit} until at least {@code count} matching events are written. */
    private static void awaitEvents(Path log, String action, String reason, int count) throws Exception {
        var found = new int[1];
        WaitLimit.until(
                count + " " + action + " " + reason + " events are written",
                () -> (found[0] = events(log, action, reason).size()) >= count,
                () -> found[0] + " of " + count + " " + action + " " + reason + " events");
    }

    /** An expired token is told so only when everything else about it verifies; drivers renew on that code. */
    @Test
    void expiredTokenIsTokenExpiredAtLoginOnlyWhenItOtherwiseVerifies(@TempDir Path home) throws Exception {
        var log = home.resolve("events.json");
        var xml = OidcAdmissionIntegrationTest.securityEventLog(home, log);
        try (var provider = new OidcAdmissionIntegrationTest.Provider(home);
                var server = OidcAdmissionIntegrationTest.configured(provider)
                        .withConfig(GraphDatabaseSettings.server_logging_config_path, xml)
                        .build()) {
            var foreign =
                    new RSAKeyGenerator(2048).keyID(provider.key.getKeyID()).generate();
            var past = Instant.now().minusSeconds(5);
            String expired = provider.token("lifecycle-subject", "expired", List.of("/db-service"), provider.key, past);
            var cases = new LinkedHashMap<String, String>();
            cases.put("expired", expired);
            cases.put(
                    "expired, foreign signature",
                    provider.token("lifecycle-subject", "expired", List.of("/db-service"), foreign, past));
            var claims =
                    new HashMap<>(SignedJWT.parse(expired).getJWTClaimsSet().toJSONObject());
            claims.put("aud", List.of("another-resource"));
            cases.put(
                    "expired, wrong audience",
                    provider.raw(claims, JWSAlgorithm.RS256, "at+jwt", provider.key.getKeyID()));
            for (var entry : cases.entrySet())
                try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(entry.getValue()))) {
                    var refused = assertThrows(Neo4jException.class, client::verifyConnectivity, entry.getKey());
                    assertEquals(
                            entry.getKey().equals("expired") ? TOKEN_EXPIRED : UNAUTHORIZED,
                            refused.code(),
                            entry.getKey());
                }
            var evidence = event(log, "AUTHENTICATION_FAILURE", "TOKEN_EXPIRED");
            assertEquals("oidc-fixture", evidence.path("provider").asText());
            String text = Files.readString(log);
            for (var token : cases.values()) for (var part : token.split("\\.")) assertFalse(text.contains(part));
        }
    }

    /**
     * Expiry ends running work: an open transaction and a statement that is still computing are terminated by
     * the server at the token's deadline, as token-expired, with no effect.
     */
    @Test
    void expiryInterruptsRunningStatementsAndOpenTransactions(@TempDir Path home) throws Exception {
        Rerun.withLifetime(
                "a statement and a transaction started before the token expires",
                Duration.ofSeconds(10),
                run -> expiryInterruptsRunningStatementsAndOpenTransactions(
                        Files.createDirectories(home.resolve("attempt-" + run.number())), run));
    }

    /**
     * A log of the server's own transaction monitor: one line per transaction it marks for termination at its
     * timeout, which for these transactions is the credential's deadline, with the server's time in milliseconds.
     */
    private static Path terminationLog(Path home, Path log) throws Exception {
        var xml = home.resolve("terminations.xml");
        Files.writeString(xml, """
            <Configuration status="ERROR"><Appenders><File name="Terminations" fileName="%s"><PatternLayout pattern="%%d{UNIX_MILLIS} %%m%%n"/></File></Appenders><Loggers><Root level="WARN"><AppenderRef ref="Terminations"/></Root></Loggers></Configuration>
            """.formatted(log));
        return xml;
    }

    /** When the server's transaction monitor marked a transaction for termination at its timeout, per line. */
    private static List<Instant> terminations(Path log) throws Exception {
        var marked = new ArrayList<Instant>();
        if (Files.exists(log))
            for (var line : Files.readAllLines(log)) {
                var entry = TERMINATION.matcher(line);
                if (entry.matches()) marked.add(Instant.ofEpochMilli(Long.parseLong(entry.group(1))));
            }
        return marked;
    }

    private static String terminationsOrFailure(Path log) {
        try {
            return terminations(log) + " in " + (Files.exists(log) ? Files.readString(log) : "no file " + log);
        } catch (Exception unreadable) {
            return "(unreadable: " + unreadable + ")";
        }
    }

    /** {@code TransactionMonitor}'s line for a transaction it marked for termination at its timeout. */
    private static final java.util.regex.Pattern TERMINATION =
            java.util.regex.Pattern.compile("(\\d+) .*Transaction .* timeout\\.");

    /** A real user function through which a statement reports, from the thread that computes it, that it runs. */
    public static final class Running {
        private static final java.util.Map<String, java.util.concurrent.CountDownLatch> REPORTS =
                new java.util.concurrent.ConcurrentHashMap<>();

        /** Takes the node the statement wrote, so it cannot be evaluated before that write. */
        @org.neo4j.procedure.UserFunction(name = "lifecycle.running")
        public boolean running(
                @org.neo4j.procedure.Name("attempt") String attempt,
                @org.neo4j.procedure.Name("written") org.neo4j.graphdb.Node written) {
            if (written == null) throw new IllegalArgumentException("the statement wrote no node");
            REPORTS.get(attempt).countDown();
            return true;
        }
    }

    private void expiryInterruptsRunningStatementsAndOpenTransactions(Path home, Rerun.Attempt run) throws Exception {
        var terminationLog = home.resolve("terminations.log");
        try (var provider = new OidcAdmissionIntegrationTest.Provider(home);
                var server = OidcAdmissionIntegrationTest.configured(provider)
                        .withConfig(new OidcSettings("fixture").group_to_role_mapping, "/db-service=lifecycle_writer")
                        .withConfig(
                                GraphDatabaseSettings.server_logging_config_path, terminationLog(home, terminationLog))
                        .withFunction(Running.class)
                        .build()) {
            administrator(server, WRITER);
            labels(server, "Interrupted", "Staged");
            // Token times are whole seconds: this is the instant the token expires.
            var expiry = Instant.now().plus(run.lifetime()).truncatedTo(ChronoUnit.SECONDS);
            var beforeExpiry = run.before(expiry, "the statement and the transaction did not start before expiry");
            String token = provider.token("lifecycle-subject", "writer", List.of("/db-service"), provider.key, expiry);
            String attempt = java.util.UUID.randomUUID().toString();
            var started = new java.util.concurrent.CountDownLatch(1);
            Running.REPORTS.put(attempt, started);
            try (var external = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token));
                    var staged = external.session(SessionConfig.forDatabase("neo4j"));
                    var computing = external.session(SessionConfig.forDatabase("neo4j"))) {
                var open = staged.beginTransaction();
                open.run("CREATE (:Staged)").consume();
                // When the statement ended, taken on the thread that ran it: a test thread that is scheduled late
                // on a loaded machine does not add to it.
                var statementEnded = new java.util.concurrent.atomic.AtomicReference<Instant>();
                var running = CompletableFuture.supplyAsync(() -> {
                    try {
                        // A write first, then the report, then pure computation with no further kernel operation.
                        return computing
                                .run(
                                        "CREATE (n:Interrupted) WITH n UNWIND CASE WHEN lifecycle.running($attempt, n)"
                                                + " THEN range(1, 4000000000) ELSE [] END AS x"
                                                + " WITH x WHERE x < 0 RETURN count(x) AS n",
                                        java.util.Map.of("attempt", attempt))
                                .single()
                                .get("n")
                                .asLong();
                    } catch (Neo4jException failure) {
                        return failure;
                    } finally {
                        statementEnded.set(Instant.now());
                    }
                });
                // Both were running before expiry: the statement says so itself, from the thread that computes it,
                // after its write. A miss runs again with a longer lifetime.
                WaitLimit.until(
                        "the statement has written and computes, or has ended",
                        () -> started.getCount() == 0 || running.isDone());
                assertEquals(0, started.getCount(), () -> "the statement ended without running: " + running.join());
                beforeExpiry.met();
                // The statement ends at expiry, which a longer lifetime puts later than the wait limit alone allows.
                var outcome = running.get(run.lifetime().toSeconds() + WaitLimit.SECONDS, TimeUnit.SECONDS);
                var ended = statementEnded.get();
                assertInstanceOf(Neo4jException.class, outcome, "the statement completed instead of ending");
                assertEquals(TOKEN_EXPIRED, ((Neo4jException) outcome).code());
                assertFalse(ended.isBefore(expiry), "ended before the token expired");
                // The transaction monitor checks every two seconds; allow scheduling slack.
                assertTrue(
                        Duration.between(expiry, ended).compareTo(Duration.ofSeconds(6)) <= 0,
                        "interruption took " + Duration.between(expiry, ended));
                // The same bound at the server, where a slow client does not count: the transaction monitor logs
                // each transaction it marks for termination at its timeout, here the credential's deadline. Its line
                // for the open transaction is the server-side time there is; none appears for the running
                // statement, so that bound above stays the client's.
                WaitLimit.until(
                        "the server's transaction monitor has logged a termination",
                        () -> !terminations(terminationLog).isEmpty(),
                        () -> "logged: " + terminationsOrFailure(terminationLog));
                var logged = terminations(terminationLog);
                for (var marked : logged) {
                    assertFalse(marked.isBefore(expiry), "the server ended a transaction before the token expired");
                    assertTrue(
                            Duration.between(expiry, marked).compareTo(Duration.ofSeconds(6)) <= 0,
                            "the server's interruption took " + Duration.between(expiry, marked));
                }
                System.err.println("[measure] after expiry the client saw the statement end within "
                        + Duration.between(expiry, ended) + "; the server marked " + logged.size()
                        + " open transaction within " + Duration.between(expiry, logged.get(logged.size() - 1)));
                var refused = assertThrows(Neo4jException.class, () -> {
                    open.run("CREATE (:Staged)").consume();
                    open.commit();
                });
                assertEquals(TOKEN_EXPIRED, refused.code());
                open.close();
                try (var later = external.session(SessionConfig.forDatabase("neo4j"))) {
                    assertEquals(
                            TOKEN_EXPIRED,
                            assertThrows(
                                            Neo4jException.class,
                                            () -> later.run("RETURN 1").consume())
                                    .code());
                }
            } finally {
                // After the sessions and the driver are closed, whether the attempt passed or not: the map is
                // static, and an entry left in it would stay until the JVM exits.
                Running.REPORTS.remove(attempt);
            }
            assertEquals(0, count(server, "Interrupted"));
            assertEquals(0, count(server, "Staged"));
        }
    }

    /**
     * A statement in a transaction that outlived its token does not start. The refusal has one security log line
     * of its own, with the external identity and without the token.
     */
    @Test
    void aStatementAfterTheTokenExpiredInAnOpenTransactionHasOneRefusalLine(@TempDir Path home) throws Exception {
        var log = SecurityLogFile.in(home.resolve("ended-logs"));
        try (var provider = new OidcAdmissionIntegrationTest.Provider(home);
                var server = OidcAdmissionIntegrationTest.configured(provider)
                        .withConfig(new OidcSettings("fixture").group_to_role_mapping, "/db-service=lifecycle_writer")
                        .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                        // The server does not terminate the transaction at expiry: its next statement reaches
                        // the authorization itself.
                        .withConfig(GraphDatabaseSettings.transaction_monitor_check_interval, Duration.ofHours(1))
                        .build()) {
            administrator(server, WRITER);
            var expiry = Instant.now().plusSeconds(8).truncatedTo(ChronoUnit.SECONDS);
            String token = provider.token("ended-subject", "writer", List.of("/db-service"), provider.key, expiry);
            try (var external = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token));
                    var session = external.session(SessionConfig.forDatabase("neo4j"))) {
                var open = session.beginTransaction();
                open.run("RETURN 1").consume();
                assertTrue(Instant.now().isBefore(expiry), "The transaction must start before expiry");
                awaitAfter(expiry.plusSeconds(1));
                var refused = assertThrows(
                        Neo4jException.class, () -> open.run("RETURN 2").consume());
                assertEquals(TOKEN_EXPIRED, refused.code());
                open.close();
            }
            // Every entry is written before its client is answered; this later one closes the count.
            try (var admin = admin(server);
                    var session = admin.session(SessionConfig.forDatabase("neo4j"))) {
                session.run("CALL db.clearQueryCaches()").consume();
            }
            log.await("action=db.clearQueryCaches", "outcome=COMPLETED");
            var entries = log.actionEvents().stream()
                    .filter(event -> "AUTHORIZATION_ENDED".equals(event.get("reason")))
                    .toList();
            assertEquals(1, entries.size(), log.text());
            var entry = entries.get(0);
            assertEquals("REFUSED", entry.get("outcome"), entry.toString());
            assertEquals("STATEMENT", entry.get("action"), entry.toString());
            assertEquals("oidc-fixture:writer", entry.get("executingUser"), entry.toString());
            assertEquals("oidc-fixture", entry.get("provider"), entry.toString());
            assertTrue(String.valueOf(entry.get("principalId")).startsWith("oidc:"), entry.toString());
            assertTrue(String.valueOf(entry.get("connectionId")).startsWith("bolt-"), entry.toString());
            assertTrue(String.valueOf(entry.get("transactionId")).matches("neo4j-transaction-\\d+"), entry.toString());
            assertFalse(log.text().contains(token), "the token is in the security log");
        }
    }

    /**
     * With the default transaction monitor the server terminates an open transaction when its token expires. The
     * transaction has the one line of that termination, whether or not the client sends another request, and the
     * statement refused afterwards adds none.
     */
    @Test
    void aTransactionTerminatedAtItsTokensExpiryHasOneLine(@TempDir Path home) throws Exception {
        var log = SecurityLogFile.in(home.resolve("terminated-logs"));
        try (var provider = new OidcAdmissionIntegrationTest.Provider(home);
                var server = OidcAdmissionIntegrationTest.configured(provider)
                        .withConfig(new OidcSettings("fixture").group_to_role_mapping, "/db-service=lifecycle_writer")
                        .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                        .build()) {
            administrator(server, WRITER);
            var expiry = Instant.now().plusSeconds(8).truncatedTo(ChronoUnit.SECONDS);
            String token = provider.token("terminated-subject", "writer", List.of("/db-service"), provider.key, expiry);
            try (var external = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token));
                    var session = external.session(SessionConfig.forDatabase("neo4j"))) {
                var open = session.beginTransaction();
                open.run("RETURN 1").consume();
                assertTrue(Instant.now().isBefore(expiry), "The transaction must start before expiry");
                // Written by the monitor at expiry, before the client asks for anything.
                String line = log.await(
                        "action=TRANSACTION_TERMINATED resource=database:neo4j outcome=REFUSED reason=AUTHORIZATION_ENDED");
                assertTrue(line.startsWith("WARN "), line);
                assertTrue(Instant.now().isAfter(expiry.minusSeconds(1)), "The line was written before expiry");
                var refused = assertThrows(
                        Neo4jException.class, () -> open.run("RETURN 2").consume());
                assertEquals(TOKEN_EXPIRED, refused.code());
                open.close();
            }
            try (var admin = admin(server);
                    var session = admin.session(SessionConfig.forDatabase("neo4j"))) {
                session.run("CALL db.clearQueryCaches()").consume();
            }
            log.await("action=db.clearQueryCaches", "outcome=COMPLETED");
            var entries = log.actionEvents().stream()
                    .filter(event -> "AUTHORIZATION_ENDED".equals(event.get("reason")))
                    .toList();
            assertEquals(1, entries.size(), log.text());
            var entry = entries.get(0);
            assertEquals("REFUSED", entry.get("outcome"), entry.toString());
            assertEquals("TRANSACTION_TERMINATED", entry.get("action"), entry.toString());
            assertEquals("oidc-fixture:writer", entry.get("executingUser"), entry.toString());
            assertEquals("oidc-fixture", entry.get("provider"), entry.toString());
            assertTrue(String.valueOf(entry.get("principalId")).startsWith("oidc:"), entry.toString());
            assertTrue(String.valueOf(entry.get("connectionId")).startsWith("bolt-"), entry.toString());
            assertTrue(String.valueOf(entry.get("transactionId")).matches("neo4j-transaction-\\d+"), entry.toString());
            assertFalse(log.text().contains(token), "the token is in the security log");
        }
    }

    /** Counts every token the driver's renewal supplier hands out. */
    private static final class Renewal implements Supplier<AuthTokenAndExpiration> {
        final AtomicInteger issued = new AtomicInteger();
        final List<String> tokens;

        Renewal(List<String> tokens) {
            this.tokens = tokens;
        }

        @Override
        public AuthTokenAndExpiration get() {
            int index = issued.getAndIncrement();
            // No expiry hint: the driver renews only when the server reports the token expired.
            return AuthTokens.bearer(tokens.get(Math.min(index, tokens.size() - 1)))
                    .expiringAt(Long.MAX_VALUE);
        }
    }

    private static String currentUser(Driver driver) {
        try (var session = driver.session(SessionConfig.forDatabase("system"))) {
            return session.run("SHOW CURRENT USER YIELD user")
                    .single()
                    .get("user")
                    .asString();
        }
    }

    /**
     * The driver's bearer manager renews once when the server reports expiry, and the renewed token for the same
     * subject continues as the same identity. A denial is not expiry: it is neither renewed nor retried.
     */
    @Test
    void bearerRenewalHappensOnceOnExpiryAndNeverOnDenial(@TempDir Path home) throws Exception {
        Rerun.withLifetime(
                "a denial before the token expires",
                Duration.ofSeconds(8),
                run -> bearerRenewalHappensOnceOnExpiryAndNeverOnDenial(
                        Files.createDirectories(home.resolve("attempt-" + run.number())), run));
    }

    private void bearerRenewalHappensOnceOnExpiryAndNeverOnDenial(Path home, Rerun.Attempt run) throws Exception {
        try (var provider = new OidcAdmissionIntegrationTest.Provider(home);
                var server = OidcAdmissionIntegrationTest.configured(provider).build()) {
            administrator(server);
            labels(server, "Denied");
            // Token times are whole seconds: this is the instant the token expires.
            var expiry = Instant.now().plus(run.lifetime()).truncatedTo(ChronoUnit.SECONDS);
            var beforeExpiry = run.before(expiry, "the denial did not come before the token expired");
            var renewal = new Renewal(List.of(
                    provider.token("same-subject", "renewing", List.of("/db-service"), provider.key, expiry),
                    provider.token(
                            "same-subject",
                            "renewing",
                            List.of("/db-service"),
                            provider.key,
                            Instant.now().plusSeconds(600))));
            try (var driver = GraphDatabase.driver(server.boltURI(), AuthTokenManagers.bearer(renewal))) {
                String before = currentUser(driver);
                try (var session = driver.session(SessionConfig.forDatabase("neo4j"))) {
                    var denied = assertThrows(
                            Neo4jException.class,
                            () -> session.executeWrite(
                                    tx -> tx.run("CREATE (:Denied)").consume()));
                    assertEquals("Neo.ClientError.Security.Forbidden", denied.code());
                }
                assertEquals(1, renewal.issued.get(), "a denial must not renew the token");
                // The login and the denial came before expiry; a miss runs again with a longer lifetime.
                beforeExpiry.met();
                awaitAfter(expiry.plusSeconds(1));
                try (var session = driver.session(SessionConfig.forDatabase("neo4j"))) {
                    int one = session.executeRead(
                            tx -> tx.run("RETURN 1 AS one").single().get("one").asInt());
                    assertEquals(1, one);
                }
                assertEquals(2, renewal.issued.get(), "expiry renews exactly once");
                assertEquals(before, currentUser(driver));
                assertEquals(2, renewal.issued.get());
            }
            assertEquals(0, count(server, "Denied"));
        }
    }

    /** An explicit transaction that outlives its token fails; renewal never replays it. */
    @Test
    void explicitTransactionIsNotReplayedAfterRenewal(@TempDir Path home) throws Exception {
        Rerun.withLifetime(
                "a transaction opened before the token expires",
                Duration.ofSeconds(8),
                run -> explicitTransactionIsNotReplayedAfterRenewal(
                        Files.createDirectories(home.resolve("attempt-" + run.number())), run));
    }

    private void explicitTransactionIsNotReplayedAfterRenewal(Path home, Rerun.Attempt run) throws Exception {
        try (var provider = new OidcAdmissionIntegrationTest.Provider(home);
                var server = OidcAdmissionIntegrationTest.configured(provider)
                        .withConfig(new OidcSettings("fixture").group_to_role_mapping, "/db-service=lifecycle_writer")
                        .build()) {
            administrator(server, WRITER);
            labels(server, "Replayed", "Fresh");
            // Token times are whole seconds: this is the instant the token expires.
            var expiry = Instant.now().plus(run.lifetime()).truncatedTo(ChronoUnit.SECONDS);
            var beforeExpiry = run.before(expiry, "the transaction did not write before the token expired");
            var renewal = new Renewal(List.of(
                    provider.token("replay-subject", "writer", List.of("/db-service"), provider.key, expiry),
                    provider.token(
                            "replay-subject",
                            "writer",
                            List.of("/db-service"),
                            provider.key,
                            Instant.now().plusSeconds(600))));
            try (var driver = GraphDatabase.driver(server.boltURI(), AuthTokenManagers.bearer(renewal));
                    var session = driver.session(SessionConfig.forDatabase("neo4j"))) {
                var transaction = session.beginTransaction();
                transaction.run("CREATE (:Replayed)").consume();
                // The transaction wrote before expiry; a miss runs again with a longer lifetime.
                beforeExpiry.met();
                awaitAfter(expiry.plusSeconds(4));
                var refused = assertThrows(Neo4jException.class, transaction::commit);
                assertEquals(TOKEN_EXPIRED, refused.code());
                transaction.close();
                session.executeWrite(tx -> tx.run("CREATE (:Fresh)").consume());
            }
            assertEquals(0, count(server, "Replayed"), "the expired transaction was replayed");
            assertEquals(1, count(server, "Fresh"));
            assertEquals(2, renewal.issued.get());
        }
    }

    private static void waitOutRefreshBound() throws InterruptedException {
        // The provider's keys are fetched at most once per retry bound.
        Thread.sleep(OidcTokenValidator.RETRY.plusMillis(500));
    }

    /** Legitimate rollover: a newly published key is trusted after one refresh; the old one while published. */
    @Test
    void rolloverTrustsANewKeyAfterOneRefreshAndKeepsThePublishedOldKey(@TempDir Path home) throws Exception {
        try (var provider = new OidcAdmissionIntegrationTest.Provider(home);
                var server = OidcAdmissionIntegrationTest.configured(provider).build()) {
            var next = new RSAKeyGenerator(2048).keyID("fixture-key-2").generate();
            var expiry = Instant.now().plusSeconds(600);
            String old = provider.token("rollover", "rollover", List.of("/db-service"), provider.key, expiry);
            String renewed = provider.token("rollover", "rollover", List.of("/db-service"), next, expiry);
            try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(old))) {
                client.verifyConnectivity();
            }
            assertEquals(1, provider.jwksRequests.get());
            provider.published.set(List.of(provider.key, next));
            waitOutRefreshBound();
            for (var token : List.of(renewed, old, renewed))
                try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token));
                        var session = client.session(SessionConfig.forDatabase("neo4j"))) {
                    assertEquals(
                            1,
                            session.run("RETURN 1 AS one").single().get("one").asInt());
                }
            assertEquals(2, provider.jwksRequests.get(), "one refresh learns the new key");
        }
    }

    /** Unknown key IDs are invalid credentials and cannot drive more than one key fetch per ten seconds. */
    @Test
    void unknownKeysAreRefusedAndRefreshAtMostOncePerBound(@TempDir Path home) throws Exception {
        var log = home.resolve("events.json");
        var xml = OidcAdmissionIntegrationTest.securityEventLog(home, log);
        try (var provider = new OidcAdmissionIntegrationTest.Provider(home);
                var server = OidcAdmissionIntegrationTest.configured(provider)
                        .withConfig(GraphDatabaseSettings.server_logging_config_path, xml)
                        .build()) {
            var expiry = Instant.now().plusSeconds(600);
            try (var client = GraphDatabase.driver(
                    server.boltURI(),
                    AuthTokens.bearer(
                            provider.token("storm", "storm", List.of("/db-service"), provider.key, expiry)))) {
                client.verifyConnectivity();
            }
            assertEquals(1, provider.jwksRequests.get());
            var storm = new ArrayList<CompletableFuture<String>>();
            for (int i = 0; i < 40; i++) {
                var unknown = new RSAKeyGenerator(2048).keyID("unknown-" + i).generate();
                String token = provider.token("storm", "storm", List.of("/db-service"), unknown, expiry);
                storm.add(CompletableFuture.supplyAsync(() -> {
                    try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token))) {
                        client.verifyConnectivity();
                        return "admitted";
                    } catch (Neo4jException refused) {
                        return refused.code();
                    }
                }));
            }
            for (var attempt : storm) assertEquals(UNAUTHORIZED, attempt.get(WaitLimit.SECONDS, TimeUnit.SECONDS));
            assertEquals(1, provider.jwksRequests.get(), "unknown keys within the bound must not refetch");
            waitOutRefreshBound();
            for (int i = 0; i < 10; i++) {
                var unknown = new RSAKeyGenerator(2048).keyID("later-" + i).generate();
                try (var client = GraphDatabase.driver(
                        server.boltURI(),
                        AuthTokens.bearer(provider.token("storm", "storm", List.of("/db-service"), unknown, expiry)))) {
                    assertEquals(
                            UNAUTHORIZED,
                            assertThrows(Neo4jException.class, client::verifyConnectivity)
                                    .code());
                }
            }
            assertEquals(2, provider.jwksRequests.get(), "one refresh per bound");
            assertEquals(
                    "oidc-fixture",
                    event(log, "AUTHENTICATION_FAILURE", "UNKNOWN_KEY")
                            .path("provider")
                            .asText());
        }
    }

    /**
     * A key the provider withdrew stops authenticating once a refresh observes the withdrawal: new logins, the
     * connections it authenticated and transactions admitted under it, which then change nothing.
     */
    @Test
    void withdrawnKeyEndsAdmissionReusedConnectionsAndActiveTransactions(@TempDir Path home) throws Exception {
        assertWithdrawalEndsAdmittedWork(home, "fixture-key-2");
    }

    /**
     * Trust is bound to the key material, not to its key ID: material the provider replaced under the same key ID
     * ends everything the old material admitted, exactly as a withdrawn key does, and the first token signed with
     * the new material is admitted after one refresh.
     */
    @Test
    void replacedKeyMaterialUnderTheSameKeyIdEndsAdmittedWorkAsAWithdrawal(@TempDir Path home) throws Exception {
        assertWithdrawalEndsAdmittedWork(home, "fixture-key");
    }

    /**
     * A commit that a withdrawn signing key refused stays {@code Unauthorized} when a policy change that does not
     * concern its user is published while the commit rolls back: a later publication is not the cause of the end.
     */
    @Test
    void anUnrelatedPublicationDuringRollbackKeepsTheSigningKeyRefusal(@TempDir Path home) throws Exception {
        var refresh = new java.util.concurrent.atomic.AtomicReference<Runnable>();
        var observer = new AuthorizationLifecycle() {
            public void initialized(AuthorizationLease lease) {}

            public void beforeCommitPermission(AuthorizationLease lease) {
                var action = refresh.getAndSet(null);
                if (action != null) action.run();
            }
        };
        try (var provider = new OidcAdmissionIntegrationTest.Provider(home);
                var server = OidcAdmissionIntegrationTest.observed(provider, observer)
                        .withConfig(new OidcSettings("fixture").group_to_role_mapping, "/db-service=lifecycle_writer")
                        .build()) {
            administrator(server, WRITER);
            labels(server, "WithdrawnDuringCommit");
            var publishing = new java.util.concurrent.atomic.AtomicBoolean();
            var published = new java.util.concurrent.atomic.AtomicBoolean();
            server.databaseManagementService()
                    .registerTransactionEventListener(
                            "neo4j", new org.neo4j.graphdb.event.TransactionEventListenerAdapter<Void>() {
                                @Override
                                public void afterRollback(
                                        org.neo4j.graphdb.event.TransactionData data,
                                        Void state,
                                        org.neo4j.graphdb.GraphDatabaseService database) {
                                    // One-shot: a later rollback on this database publishes nothing again.
                                    if (!publishing.compareAndSet(false, true)) return;
                                    try (var admin = admin(server);
                                            var system = admin.session(SessionConfig.forDatabase("system"))) {
                                        system.run("CREATE ROLE unrelated_to_the_signing_key")
                                                .consume();
                                        published.set(true);
                                    }
                                }
                            });
            var next = new RSAKeyGenerator(2048).keyID("next-key").generate();
            var expiry = Instant.now().plusSeconds(600);
            var oldToken = provider.token("writer", "writer", List.of("/db-service"), provider.key, expiry);
            var newToken = provider.token("writer", "writer", List.of("/db-service"), next, expiry);
            try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(oldToken));
                    var graph = client.session(SessionConfig.forDatabase("neo4j"));
                    var transaction = graph.beginTransaction()) {
                transaction.run("CREATE (:WithdrawnDuringCommit)").consume();
                provider.published.set(List.of(next));
                waitOutRefreshBound();
                refresh.set(() -> {
                    try (var fresh = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(newToken))) {
                        fresh.verifyConnectivity();
                    }
                });
                var refused = assertThrows(Neo4jException.class, transaction::commit);
                assertNull(refresh.get(), "The final permission check must follow the key refresh");
                assertTrue(published.get(), "The policy change must commit during rollback");
                assertEquals(UNAUTHORIZED, refused.code(), refused.getMessage());
                assertTrue(refused.getMessage().contains("CANCELLED_BEFORE_EFFECT"), refused.getMessage());
            }
            assertEquals(0, count(server, "WithdrawnDuringCommit"));
        }
    }

    /** The provider stops publishing its key and signs with new material under {@code nextKeyId}. */
    private static void assertWithdrawalEndsAdmittedWork(Path home, String nextKeyId) throws Exception {
        var log = home.resolve("events.json");
        var xml = OidcAdmissionIntegrationTest.securityEventLog(home, log);
        try (var provider = new OidcAdmissionIntegrationTest.Provider(home);
                var server = OidcAdmissionIntegrationTest.configured(provider)
                        .withConfig(new OidcSettings("fixture").group_to_role_mapping, "/db-service=lifecycle_writer")
                        .withConfig(GraphDatabaseSettings.server_logging_config_path, xml)
                        .build()) {
            administrator(server, WRITER);
            labels(server, "Withdrawn");
            RSAKey next = new RSAKeyGenerator(2048).keyID(nextKeyId).generate();
            var expiry = Instant.now().plusSeconds(600);
            String compromised =
                    provider.token("withdrawal", "withdrawal", List.of("/db-service"), provider.key, expiry);
            String replacement = provider.token("withdrawal", "withdrawal", List.of("/db-service"), next, expiry);
            try (var external = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(compromised));
                    var session = external.session(SessionConfig.forDatabase("neo4j"))) {
                var active = session.beginTransaction();
                active.run("CREATE (:Withdrawn)").consume();
                provider.published.set(List.of(next));
                waitOutRefreshBound();
                try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(replacement))) {
                    client.verifyConnectivity();
                }
                assertEquals(2, provider.jwksRequests.get(), "one refresh learns the new material");
                var refused = assertThrows(Neo4jException.class, () -> {
                    active.run("CREATE (:Withdrawn)").consume();
                    active.commit();
                });
                assertEquals(UNAUTHORIZED, refused.code());
                active.close();
                try (var reused = external.session(SessionConfig.forDatabase("neo4j"))) {
                    assertEquals(
                            UNAUTHORIZED,
                            assertThrows(
                                            Neo4jException.class,
                                            () -> reused.run("RETURN 1").consume())
                                    .code());
                }
            }
            try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(compromised))) {
                assertEquals(
                        UNAUTHORIZED,
                        assertThrows(Neo4jException.class, client::verifyConnectivity)
                                .code());
            }
            assertEquals(0, count(server, "Withdrawn"));
            assertEquals(
                    "oidc-fixture",
                    event(log, "AUTHORIZATION_DENIED", "KEY_WITHDRAWN")
                            .path("provider")
                            .asText());
        }
    }

    /**
     * A slow key endpoint holds up only the login that needs the fetch. Transactions of admitted connections and
     * logins with an already trusted key carry on with current trust meanwhile; nobody waits for the fetch.
     *
     * <p>The key endpoint is held by the test, so "nobody waits" is not a measured time: the transactions and the
     * trusted login end while the endpoint has not answered and the fetch's own request deadline has not passed.
     * An attempt in which that deadline passed under the hold proves nothing and runs again.
     */
    @Test
    void slowKeyEndpointStallsNeitherTransactionBeginsNorTrustedLogins(@TempDir Path home) throws Exception {
        Rerun.onFixtureMiss(
                "work beside a held key fetch",
                run -> slowKeyEndpointStallsNeitherTransactionBeginsNorTrustedLogins(
                        Files.createDirectories(home.resolve("attempt-" + run.number())), run));
    }

    private void slowKeyEndpointStallsNeitherTransactionBeginsNorTrustedLogins(Path home, Rerun.Attempt run)
            throws Exception {
        try (var provider = new OidcAdmissionIntegrationTest.Provider(home);
                var server = OidcAdmissionIntegrationTest.configured(provider).build()) {
            var expiry = Instant.now().plusSeconds(600);
            String known = provider.token("slow", "slow", List.of("/db-service"), provider.key, expiry);
            try (var external = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(known))) {
                external.verifyConnectivity();
                assertEquals(1, provider.jwksRequests.get());
                waitOutRefreshBound();
                var unknown = new RSAKeyGenerator(2048).keyID("slow-unknown").generate();
                String fetching = provider.token("slow", "slow", List.of("/db-service"), unknown, expiry);
                var hold = provider.holdKeys();
                var held = run.within(
                        OidcTokenValidator.REQUEST_DEADLINE, OidcAdmissionIntegrationTest.HELD_PAST_REQUEST_DEADLINE);
                var slowLogin = CompletableFuture.supplyAsync(() -> {
                    try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(fetching))) {
                        client.verifyConnectivity();
                        return "admitted";
                    } catch (Neo4jException refused) {
                        return refused.code();
                    }
                });
                provider.awaitKeyRequests(2);
                var timed = new ArrayList<CompletableFuture<Duration>>();
                for (int i = 0; i < 8; i++)
                    timed.add(CompletableFuture.supplyAsync(() -> {
                        long started = System.nanoTime();
                        try (var session = external.session(SessionConfig.forDatabase("neo4j"))) {
                            assertEquals(
                                    1,
                                    session.run("RETURN 1 AS one")
                                            .single()
                                            .get("one")
                                            .asInt());
                        }
                        return Duration.ofNanos(System.nanoTime() - started);
                    }));
                timed.add(CompletableFuture.supplyAsync(() -> {
                    long started = System.nanoTime();
                    try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(known))) {
                        client.verifyConnectivity();
                    }
                    return Duration.ofNanos(System.nanoTime() - started);
                }));
                var longest = Duration.ZERO;
                for (var each : timed) {
                    var took = each.get(WaitLimit.SECONDS, TimeUnit.SECONDS);
                    if (took.compareTo(longest) > 0) longest = took;
                }
                assertTrue(hold.held(), "the key endpoint answered");
                assertFalse(slowLogin.isDone(), "the login that needs the fetch ended without the key endpoint");
                // Every transaction and the trusted login ended while the key endpoint was held and before the
                // fetch could end at its own deadline: none of them waited for the key fetch.
                held.check();
                System.err.println("[measure] the longest of " + timed.size() + " beside a held key fetch: " + longest);
                hold.release();
                assertEquals(UNAUTHORIZED, slowLogin.get(WaitLimit.SECONDS, TimeUnit.SECONDS));
                held.end();
                assertEquals(2, provider.jwksRequests.get());
            }
        }
    }

    /**
     * A healthy provider is never reported as an outage: logins that arrive while the first key fetch after start
     * is in progress at a slow key endpoint wait for that fetch and are admitted, and no provider-unavailable
     * evidence is written.
     */
    @Test
    void concurrentFirstLoginsBehindASlowKeyEndpointAreAdmitted(@TempDir Path home) throws Exception {
        Rerun.onFixtureMiss(
                "first logins behind a held key fetch",
                run -> concurrentFirstLoginsBehindASlowKeyEndpointAreAdmitted(
                        Files.createDirectories(home.resolve("attempt-" + run.number())), run));
    }

    private void concurrentFirstLoginsBehindASlowKeyEndpointAreAdmitted(Path home, Rerun.Attempt run) throws Exception {
        var log = home.resolve("events.json");
        var xml = OidcAdmissionIntegrationTest.securityEventLog(home, log);
        try (var provider = new OidcAdmissionIntegrationTest.Provider(home);
                var server = OidcAdmissionIntegrationTest.configured(provider)
                        .withConfig(GraphDatabaseSettings.server_logging_config_path, xml)
                        .build();
                var threads = Executors.newFixedThreadPool(8)) {
            var hold = provider.holdKeys();
            String token = provider.token(
                    "first",
                    "first",
                    List.of("/db-service"),
                    provider.key,
                    Instant.now().plusSeconds(600));
            Supplier<String> login = () -> {
                try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token))) {
                    client.verifyConnectivity();
                    return "admitted";
                } catch (Neo4jException refused) {
                    return refused.code();
                }
            };
            var logins = new ArrayList<CompletableFuture<String>>();
            var held = run.within(
                    OidcTokenValidator.REQUEST_DEADLINE, OidcAdmissionIntegrationTest.HELD_PAST_REQUEST_DEADLINE);
            logins.add(CompletableFuture.supplyAsync(login, threads));
            provider.awaitKeyRequests(1);
            for (int i = 0; i < 7; i++) logins.add(CompletableFuture.supplyAsync(login, threads));
            // The key endpoint is held: the seven later logins are seen waiting for the first one's fetch.
            OidcAdmissionIntegrationTest.awaitLoginsWaitingForKeys(7, logins);
            for (var each : logins) assertFalse(each.isDone(), "a login ended before the key endpoint answered");
            held.check();
            hold.release();
            for (var each : logins) assertEquals("admitted", each.get(WaitLimit.SECONDS, TimeUnit.SECONDS));
            held.end();
            assertEquals(1, provider.jwksRequests.get(), "one fetch for every waiting login");
            awaitEvents(log, "AUTHENTICATION_SUCCESS", "AUTHENTICATED", logins.size());
            assertEquals(List.of(), events(log, "TRUST_FAILURE", "PROVIDER_UNAVAILABLE"));
        }
    }

    /** While the key endpoint is down, current trust admits known keys; an unknown key is an outage. */
    @Test
    void keyEndpointOutageKeepsOnlyCurrentTrust(@TempDir Path home) throws Exception {
        try (var provider = new OidcAdmissionIntegrationTest.Provider(home);
                var server = OidcAdmissionIntegrationTest.configured(provider).build()) {
            var expiry = Instant.now().plusSeconds(600);
            String known = provider.token("outage", "outage", List.of("/db-service"), provider.key, expiry);
            try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(known))) {
                client.verifyConnectivity();
            }
            provider.jwksUnavailable = true;
            waitOutRefreshBound();
            var unknown = new RSAKeyGenerator(2048).keyID("during-outage").generate();
            try (var client = GraphDatabase.driver(
                    server.boltURI(),
                    AuthTokens.bearer(provider.token("outage", "outage", List.of("/db-service"), unknown, expiry)))) {
                assertEquals(
                        "Neo.TransientError.Security.AuthProviderFailed",
                        assertThrows(Neo4jException.class, client::verifyConnectivity)
                                .code());
            }
            try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(known));
                    var session = client.session(SessionConfig.forDatabase("neo4j"))) {
                assertEquals(
                        1, session.run("RETURN 1 AS one").single().get("one").asInt());
            }
            assertEquals(2, provider.jwksRequests.get());
        }
    }
}
