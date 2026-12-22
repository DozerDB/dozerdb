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

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.dozerdb.test.Rerun;
import org.dozerdb.test.WaitLimit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.driver.AuthToken;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.TransactionConfig;
import org.neo4j.graphdb.GraphDatabaseService;
import org.neo4j.graphdb.security.AuthTokenExpiredException;
import org.neo4j.graphdb.security.AuthorizationViolationException;
import org.neo4j.kernel.api.KernelTransaction;
import org.neo4j.kernel.api.exceptions.Status;
import org.neo4j.kernel.impl.coreapi.InternalTransaction;
import org.neo4j.procedure.Context;
import org.neo4j.procedure.Mode;
import org.neo4j.procedure.Name;
import org.neo4j.procedure.Procedure;

/**
 * A transaction derived from an admitted one is bounded by its origin's transaction timeout whichever provider
 * admitted the origin: the server's transaction monitor ends it at that bound while it is idle, and nothing is
 * derived after it. Real Bolt clients against the real kernel; the origin's bound is the timeout the client
 * configures on its transaction, and for the external identity it is earlier than the token's expiry. When the
 * token expires first, the derived transaction is ended then, as token-expired, and does not outlive the token.
 */
class DerivedBoundIntegrationTest {
    private static final String PASSWORD = "derived-bound-canary-123";
    private static final Map<String, Derived> DERIVED = new ConcurrentHashMap<>();

    /** What the procedure left behind: its service, and the open transaction it derived with it. */
    private record Derived(GraphDatabaseService database, InternalTransaction transaction, KernelTransaction kernel) {}

    /** Opens a transaction from inside the client's own, asks for no timeout, and leaves it open and idle. */
    public static class Derive {
        @Context
        public GraphDatabaseService database;

        @Procedure(name = "bound.derive", mode = Mode.READ)
        public void derive(@Name("key") String key) {
            var transaction = (InternalTransaction) database.beginTx();
            DERIVED.put(key, new Derived(database, transaction, transaction.kernelTransaction()));
        }
    }

    @Test
    void anIdleNativeDerivedTransactionIsEndedAtItsOriginsBound(@TempDir Path home) throws Exception {
        endedAtItsOriginsBound(home, false, false);
    }

    @Test
    void anIdleExternalDerivedTransactionIsEndedAtItsOriginsBound(@TempDir Path home) throws Exception {
        endedAtItsOriginsBound(home, true, false);
    }

    @Test
    void anIdleExternalDerivedTransactionIsEndedAsTokenExpiredWhenItsTokenExpiresFirst(@TempDir Path home)
            throws Exception {
        endedAtItsOriginsBound(home, true, true);
    }

    /**
     * @param tokenFirst the attempt's lifetime is the token's and the client's timeout is far later; otherwise the
     *     lifetime is the client's timeout and the token expires far later
     */
    private static void endedAtItsOriginsBound(Path home, boolean external, boolean tokenFirst) throws Exception {
        Rerun.withLifetime(
                "a transaction derived before its origin's bound",
                // Not a wait limit: the transaction timeout the client configures, which is the origin's bound, or
                // the token's lifetime, which is in whole seconds.
                Duration.ofSeconds(tokenFirst ? 8 : 6),
                run -> endedAtItsOriginsBound(
                        Files.createDirectories(home.resolve("attempt-" + run.number())), run, external, tokenFirst));
    }

    private static void endedAtItsOriginsBound(Path home, Rerun.Attempt run, boolean external, boolean tokenFirst)
            throws Exception {
        String key = UUID.randomUUID().toString();
        try (var provider = new OidcAdmissionIntegrationTest.Provider(home);
                var server = OidcAdmissionIntegrationTest.configured(provider)
                        .withConfig(new OidcSettings("fixture").group_to_role_mapping, "/db-service=bound_reader")
                        .withConfig(GraphDatabaseSettings.procedure_unrestricted, List.of("bound.*"))
                        .withProcedure(Derive.class)
                        .build()) {
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
                system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO '" + PASSWORD + "'")
                        .consume();
            }
            try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", PASSWORD));
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                for (var statement : List.of(
                        "CREATE ROLE bound_reader",
                        "GRANT ACCESS ON DATABASE neo4j TO bound_reader",
                        "GRANT MATCH {*} ON GRAPH neo4j TO bound_reader",
                        "CREATE USER local SET PASSWORD '" + PASSWORD + "' CHANGE NOT REQUIRED",
                        "GRANT ROLE bound_reader TO local"))
                    system.run(statement).consume();
            }
            // Not a wait limit: later than every lifetime an attempt can have. It is the token's lifetime where the
            // origin's bound is the configured transaction timeout, and that timeout where the token expires first.
            Duration far = WaitLimit.DURATION.multipliedBy(4);
            var expiry = Instant.now().plus(tokenFirst ? run.lifetime() : far).truncatedTo(ChronoUnit.SECONDS);
            AuthToken credentials = external
                    ? AuthTokens.bearer(
                            provider.token("bound-subject", "bounded", List.of("/db-service"), provider.key, expiry))
                    : AuthTokens.basic("local", PASSWORD);
            Duration configured = tokenFirst ? far : run.lifetime();
            try (var client = GraphDatabase.driver(server.boltURI(), credentials);
                    var session = client.session(SessionConfig.forDatabase("neo4j"))) {
                // The client logs in and the origin is admitted after this instant, so the bound, of the timeout or
                // of the token, ends no earlier than the window does and is no longer than from here to its end.
                var begun = Instant.now();
                var end = tokenFirst ? expiry : begun.plus(configured);
                Duration bound = Duration.between(begun, end);
                var beforeBound = run.before(end, "the transaction was not derived before its origin's bound");
                var origin = session.beginTransaction(
                        TransactionConfig.builder().withTimeout(configured).build());
                origin.run("CALL bound.derive($key)", Map.of("key", key)).consume();
                var derived = DERIVED.get(key);
                assertNotNull(derived, "the procedure derived no transaction");
                beforeBound.met();

                // It asked for no timeout and has what was left of its origin's, or of its token, when it began.
                long timeout = derived.kernel().timeout().timeoutNanos();
                assertTrue(
                        timeout > 0 && timeout <= bound.toNanos(),
                        "the derived transaction's timeout is " + timeout + " ns under a bound of " + bound);

                // Nothing touches the derived transaction: only the transaction monitor can end it.
                while (!Instant.now().isAfter(end)) Thread.sleep(25);
                WaitLimit.until(
                        "the transaction monitor ended the idle derived transaction",
                        () -> derived.kernel().getReasonIfTerminated().isPresent());
                // A token that expired is reported as that, so that the client renews it; a timeout is not.
                var reason = derived.kernel().getReasonIfTerminated().orElseThrow();
                if (tokenFirst) assertEquals(Status.Security.TokenExpired, reason);
                else assertNotEquals(Status.Security.TokenExpired, reason);

                // Nothing is derived after the bound either.
                Class<? extends RuntimeException> refusal =
                        tokenFirst ? AuthTokenExpiredException.class : AuthorizationViolationException.class;
                assertThrows(refusal, () -> {
                    try (var late = derived.database().beginTx();
                            var nodes = late.getAllNodes()) {
                        nodes.iterator().hasNext();
                    }
                });
                try {
                    origin.close();
                } catch (RuntimeException ended) {
                    // The origin reached the same bound; how its close is answered is not this test's subject.
                }
            } finally {
                // Closed while its server runs: the test left it open, and a shutdown would wait for it.
                var left = DERIVED.remove(key);
                if (left != null) left.transaction().close();
            }
        }
    }
}
