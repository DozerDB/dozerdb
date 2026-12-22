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

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.SignedJWT;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.dozerdb.test.Rerun;
import org.dozerdb.test.WaitLimit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.configuration.Config;

/**
 * The frozen key-trust profile of the actual validator against a real HTTPS key endpoint, with a controlled
 * monotonic clock for freshness and retry bounds. Token times use the real wall clock.
 *
 * <p>A slow key endpoint is one the test holds ({@code Provider.holdKeys}): it answers when the test lets it. What
 * must not wait for a key fetch is shown to end while the endpoint is held, and what must wait is seen waiting
 * before the endpoint is released, so no assertion compares a measured time with a bound. The one real-time bound
 * left is the product's own request deadline, which ends a held fetch: an attempt in which it passed under the hold
 * proves nothing and runs again ({@link Rerun#onFixtureMiss}).
 */
class OidcKeyTrustIntegrationTest {
    /** A monotonic clock the test advances; it never moves on its own. */
    private static final class Clock implements LongSupplier {
        private volatile long now = 7_000_000_000L;

        @Override
        public long getAsLong() {
            return now;
        }

        void advance(Duration duration) {
            now += duration.toNanos();
        }
    }

    private static OidcTokenValidator validator(OidcAdmissionIntegrationTest.Provider provider, Clock clock)
            throws Exception {
        var settings = new OidcSettings("fixture");
        var config = Config.newBuilder()
                .set(settings.issuer, provider.issuer())
                .set(settings.audience, List.of("dozerdb"))
                .set(settings.jwks_uri, provider.issuer() + "/jwks")
                .set(settings.ca_bundle, provider.ca)
                .set(settings.username_claim, "preferred_username")
                .set(settings.groups_claim, "groups")
                .build();
        return new OidcTokenValidator(config, settings, true, clock);
    }

    private static String token(OidcAdmissionIntegrationTest.Provider provider, RSAKey key) throws Exception {
        return provider.token(
                "trust", "trust", List.of("/db-service"), key, Instant.now().plusSeconds(600));
    }

    /**
     * An intentional freeze: these bounds are published to operators, so changing either is a documented profile
     * change, not a refactoring. The behavioural edges are pinned by the tests below.
     */
    @Test
    void publishedConstantsAreTheFrozenProfile() {
        assertEquals(Duration.ofMinutes(5), OidcTokenValidator.FRESHNESS);
        assertEquals(Duration.ofSeconds(10), OidcTokenValidator.RETRY);
        // The request deadline and the fetch bound are pinned here by value; the tests below show that a login is
        // released by them, without measuring how long that took.
        assertEquals(Duration.ofSeconds(5), OidcTokenValidator.REQUEST_DEADLINE);
        assertEquals(OidcTokenValidator.REQUEST_DEADLINE.multipliedBy(2), OidcTokenValidator.FETCH_BOUND);
        // A login waits for at most one fetch only while no second fetch can start within one fetch's bound.
        assertTrue(OidcTokenValidator.RETRY.compareTo(OidcTokenValidator.FETCH_BOUND) >= 0);
    }

    /** A withdrawn key keeps verifying only until the key set's freshness ends, then never again. */
    @Test
    void withdrawnKeyIsTrustedAtMostUntilFreshnessEnds(@TempDir Path home) throws Exception {
        var clock = new Clock();
        try (var provider = new OidcAdmissionIntegrationTest.Provider(home);
                var validator = validator(provider, clock)) {
            String old = token(provider, provider.key);
            var verified = validator.verify(old);
            var identity = verified.identity();
            assertEquals(provider.key.getKeyID(), identity.keyId());
            assertEquals(provider.key.computeThumbprint().toString(), identity.keyThumbprint());
            assertTrue(identity.credentialId().startsWith("credential:"));
            assertNotEquals(identity.principalId(), identity.credentialId());
            assertEquals(1, provider.jwksRequests.get());
            var next = new RSAKeyGenerator(2048).keyID("fixture-key-2").generate();
            provider.published.set(List.of(next));
            clock.advance(OidcTokenValidator.FRESHNESS.minusNanos(1));
            validator.verify(old);
            assertTrue(validator.trusts(identity.keyId(), identity.keyThumbprint()));
            assertEquals(1, provider.jwksRequests.get(), "a fresh key set is not refetched");
            clock.advance(Duration.ofNanos(1));
            var refused = assertThrows(OidcTokenValidator.Rejected.class, () -> validator.verify(old));
            assertTrue(refused.unknownKey);
            assertEquals(2, provider.jwksRequests.get());
            assertFalse(
                    validator.trusts(identity.keyId(), identity.keyThumbprint()),
                    "a withdrawn key is no longer trusted");
            var renewed = validator.verify(token(provider, next)).identity();
            assertTrue(validator.trusts(renewed.keyId(), renewed.keyThumbprint()));
        }
    }

    /**
     * Trust belongs to the key material. Material replaced under the same key ID is a withdrawal of the old
     * material, and the first token signed with the new material causes one bounded refresh, as an unknown key ID
     * does.
     */
    @Test
    void replacedMaterialUnderTheSameKeyIdIsAWithdrawal(@TempDir Path home) throws Exception {
        var clock = new Clock();
        try (var provider = new OidcAdmissionIntegrationTest.Provider(home);
                var validator = validator(provider, clock)) {
            String old = token(provider, provider.key);
            var admitted = validator.verify(old).identity();
            var replaced =
                    new RSAKeyGenerator(2048).keyID(provider.key.getKeyID()).generate();
            provider.published.set(List.of(replaced));
            String renewed = token(provider, replaced);
            // Within the retry bound the held material decides, and no fetch is made.
            assertThrows(OidcTokenValidator.Rejected.class, () -> validator.verify(renewed));
            assertEquals(1, provider.jwksRequests.get());
            assertTrue(validator.trusts(admitted.keyId(), admitted.keyThumbprint()));
            clock.advance(OidcTokenValidator.RETRY);
            var current = validator.verify(renewed).identity();
            assertEquals(2, provider.jwksRequests.get(), "one refresh learns the replaced material");
            assertEquals(admitted.keyId(), current.keyId());
            assertNotEquals(admitted.keyThumbprint(), current.keyThumbprint());
            assertFalse(
                    validator.trusts(admitted.keyId(), admitted.keyThumbprint()),
                    "the old material is withdrawn although its key ID is still published");
            assertTrue(validator.trusts(current.keyId(), current.keyThumbprint()));
            assertThrows(OidcTokenValidator.Rejected.class, () -> validator.verify(old));
            assertEquals(2, provider.jwksRequests.get());
        }
    }

    /** Each token is its own credential origin: two tokens of one subject share the principal, never the origin. */
    @Test
    void tokensOfOneSubjectHaveDistinctCredentialIds(@TempDir Path home) throws Exception {
        var clock = new Clock();
        try (var provider = new OidcAdmissionIntegrationTest.Provider(home);
                var validator = validator(provider, clock)) {
            var expiry = Instant.now().plusSeconds(600);
            String firstToken = provider.token("trust", "trust", List.of("/db-service"), provider.key, expiry);
            String renewedToken =
                    provider.token("trust", "trust", List.of("/db-service"), provider.key, expiry.plusSeconds(1));
            var first = validator.verify(firstToken).identity();
            var renewed = validator.verify(renewedToken).identity();
            assertEquals(first.principalId(), renewed.principalId());
            assertNotEquals(first.credentialId(), renewed.credentialId());
            assertEquals(
                    first.credentialId(),
                    validator.verify(firstToken).identity().credentialId());
        }
    }

    /**
     * A stale key set is refreshed by one fetch in the background. The callers that ask for it and a trust check
     * return at once and keep current trust; a login, which needs a fresh key set, waits for that fetch and verifies
     * with its result instead of being refused as an outage.
     */
    @Test
    void keyRefreshIsSingleFlightAndAwaitedOnlyByLogins(@TempDir Path home) throws Exception {
        Rerun.onFixtureMiss(
                "a held key refresh",
                run -> keyRefreshIsSingleFlightAndAwaitedOnlyByLogins(
                        Files.createDirectories(home.resolve("attempt-" + run.number())), run));
    }

    private void keyRefreshIsSingleFlightAndAwaitedOnlyByLogins(Path home, Rerun.Attempt run) throws Exception {
        var clock = new Clock();
        try (var provider = new OidcAdmissionIntegrationTest.Provider(home);
                var validator = validator(provider, clock);
                var threads = new Threads(1)) {
            String known = token(provider, provider.key);
            var admitted = validator.verify(known).identity();
            clock.advance(OidcTokenValidator.FRESHNESS);
            var hold = provider.holdKeys();
            var held = run.within(
                    OidcTokenValidator.REQUEST_DEADLINE, OidcAdmissionIntegrationTest.HELD_PAST_REQUEST_DEADLINE);
            var refresh = validator.refreshIfStale();
            var again = validator.refreshIfStale();
            provider.awaitKeyRequests(2);
            validator.refreshIfStale();
            assertTrue(validator.trusts(admitted.keyId(), admitted.keyThumbprint()));
            // The key set's freshness has ended and its refresh is in progress: the login waits for it.
            var login = CompletableFuture.supplyAsync(
                    () -> {
                        try {
                            return (Object) validator.verify(known).identity();
                        } catch (Exception refused) {
                            return refused;
                        }
                    },
                    threads);
            OidcAdmissionIntegrationTest.awaitLoginsWaitingForKeys(1, List.of(login));
            assertTrue(hold.held(), "the key endpoint answered");
            assertFalse(refresh.isDone(), "the held fetch had already ended");
            assertFalse(login.isDone(), "the login did not wait for the refresh in progress");
            // The three refresh calls and the trust check returned, and the login is waiting, while the key endpoint
            // was held and before the fetch could end at its own deadline: only the login waits for the fetch.
            held.check();
            hold.release();
            var verified =
                    assertInstanceOf(AuthenticatedIdentity.class, login.get(WaitLimit.SECONDS, TimeUnit.SECONDS));
            assertEquals(admitted.keyThumbprint(), verified.keyThumbprint());
            refresh.get(WaitLimit.SECONDS, TimeUnit.SECONDS);
            again.get(WaitLimit.SECONDS, TimeUnit.SECONDS);
            held.end();
            assertEquals(2, provider.jwksRequests.get(), "one fetch for every caller, the login included");
            validator.verify(known);
            assertEquals(2, provider.jwksRequests.get(), "the refreshed set is fresh");
        }
    }

    /** Logins that arrive while the first key fetch is in progress wait for it, and that one fetch serves all. */
    @Test
    void firstLoginsWaitForTheFetchInProgress(@TempDir Path home) throws Exception {
        Rerun.onFixtureMiss(
                "first logins behind a held key fetch",
                run -> firstLoginsWaitForTheFetchInProgress(
                        Files.createDirectories(home.resolve("attempt-" + run.number())), run));
    }

    private void firstLoginsWaitForTheFetchInProgress(Path home, Rerun.Attempt run) throws Exception {
        var clock = new Clock();
        try (var provider = new OidcAdmissionIntegrationTest.Provider(home);
                var validator = validator(provider, clock)) {
            String known = token(provider, provider.key);
            var hold = provider.holdKeys();
            try (var threads = new Threads(8)) {
                var logins = new ArrayList<CompletableFuture<Exception>>();
                var held = run.within(
                        OidcTokenValidator.REQUEST_DEADLINE, OidcAdmissionIntegrationTest.HELD_PAST_REQUEST_DEADLINE);
                logins.add(attempt(validator, known, threads));
                provider.awaitKeyRequests(1);
                for (int i = 0; i < 7; i++) logins.add(attempt(validator, known, threads));
                // The key endpoint is held: the seven later logins are seen waiting for the first one's fetch.
                OidcAdmissionIntegrationTest.awaitLoginsWaitingForKeys(7, logins);
                for (var login : logins) assertFalse(login.isDone(), "a login ended before the key endpoint answered");
                held.check();
                hold.release();
                for (var login : logins) assertNull(login.get(WaitLimit.SECONDS, TimeUnit.SECONDS));
                held.end();
            }
            assertEquals(1, provider.jwksRequests.get());
        }
    }

    /**
     * Closing the validator stops its refreshes: the background fetch in progress ends, its thread carries the
     * server's thread prefix, and no fetch starts afterwards, in the background or for a login.
     */
    @Test
    void closeStopsKeyRefreshes(@TempDir Path home) throws Exception {
        var clock = new Clock();
        try (var provider = new OidcAdmissionIntegrationTest.Provider(home);
                var validator = validator(provider, clock)) {
            String known = token(provider, provider.key);
            validator.verify(known);
            clock.advance(OidcTokenValidator.FRESHNESS);
            // The key endpoint never answers this fetch: only the close below can end it before its own deadline.
            provider.holdKeys();
            var refresh = validator.refreshIfStale();
            provider.awaitKeyRequests(2);
            assertTrue(
                    Thread.getAllStackTraces().keySet().stream()
                            .anyMatch(thread -> thread.getName().equals("dozer-oidc-key-refresh")),
                    "no dozer-oidc-key-refresh thread");
            validator.close();
            assertTrue(refresh.isDone(), "close returned before the refresh in progress ended");
            clock.advance(OidcTokenValidator.RETRY);
            validator.refreshIfStale().get(WaitLimit.SECONDS, TimeUnit.SECONDS);
            assertThrows(OidcTokenValidator.Unavailable.class, () -> validator.verify(known));
            assertEquals(2, provider.jwksRequests.get(), "a fetch ran after close");
        }
    }

    /**
     * A login that waits for another caller's fetch learns only what that fetch learned: when the fetch fails, or
     * runs past its request deadline, the login is refused as a provider outage within that deadline, never as an
     * invalid credential, and it makes no fetch of its own.
     *
     * <p>The key endpoint is held while the login is seen waiting. For the failure it is then released and answers
     * 503. For the overrun it stays held: the refusal arrives although the endpoint never answered, so it is the
     * request deadline ({@link #publishedConstantsAreTheFrozenProfile} pins its value) that released the login. In
     * both cases it arrives within that deadline and a second.
     */
    @Test
    void aLoginWaitingForAFailedOrOverrunFetchIsAnOutage(@TempDir Path home) throws Exception {
        for (var failure : List.of("fails", "overruns"))
            Rerun.onFixtureMiss(
                    "a login behind a held key fetch that " + failure,
                    run -> aLoginWaitingForAFailedOrOverrunFetchIsAnOutage(
                            Files.createDirectories(home.resolve(failure + "-attempt-" + run.number())), failure, run));
    }

    private void aLoginWaitingForAFailedOrOverrunFetchIsAnOutage(Path home, String failure, Rerun.Attempt run)
            throws Exception {
        var clock = new Clock();
        try (var provider = new OidcAdmissionIntegrationTest.Provider(home);
                var validator = validator(provider, clock);
                var threads = new Threads(1)) {
            String known = token(provider, provider.key);
            validator.verify(known);
            clock.advance(OidcTokenValidator.FRESHNESS);
            provider.jwksUnavailable = failure.equals("fails");
            var hold = provider.holdKeys();
            var held = run.within(
                    OidcTokenValidator.REQUEST_DEADLINE, OidcAdmissionIntegrationTest.HELD_PAST_REQUEST_DEADLINE);
            var refresh = validator.refreshIfStale();
            provider.awaitKeyRequests(2);
            long started = System.nanoTime();
            // The refusal's own bound, in both cases: a loaded host runs the scenario again, a product that is late
            // every time fails at the wait limit.
            var inTime = run.within(
                    OidcTokenValidator.REQUEST_DEADLINE.plusSeconds(1),
                    failure + ": the refusal did not arrive within the request deadline");
            var login = attempt(validator, known, threads);
            OidcAdmissionIntegrationTest.awaitLoginsWaitingForKeys(1, List.of(login));
            assertFalse(login.isDone(), failure + ": the login did not wait for the fetch in progress");
            // The login was seen waiting while the fetch could only be waiting for the held key endpoint.
            held.check();
            if (failure.equals("fails")) hold.release();
            else held.end();
            var refused = login.get(WaitLimit.SECONDS, TimeUnit.SECONDS);
            inTime.met();
            var waited = Duration.ofNanos(System.nanoTime() - started);
            assertInstanceOf(OidcTokenValidator.Unavailable.class, refused, failure);
            refresh.get(WaitLimit.SECONDS, TimeUnit.SECONDS);
            if (failure.equals("fails")) held.end();
            else
                // Nothing but the fetch's own request deadline can have ended it: the key endpoint is still held.
                assertTrue(hold.held(), failure + ": the key endpoint answered");
            System.err.println("[measure] a login behind a held key fetch that " + failure + " was refused after "
                    + waited + " (request deadline " + OidcTokenValidator.REQUEST_DEADLINE + ")");
            assertEquals(2, provider.jwksRequests.get(), failure + ": the waiting login fetched itself");
        }
    }

    /**
     * A login waiting for a fetch when the validator closes ends as an outage within the fetch's bound: it ends
     * while the key endpoint is still held and before the fetch's own request deadline, so the close ended it.
     */
    @Test
    void aLoginWaitingWhenTheValidatorClosesIsAnOutage(@TempDir Path home) throws Exception {
        Rerun.onFixtureMiss(
                "a close while a login waits for a held key fetch",
                run -> aLoginWaitingWhenTheValidatorClosesIsAnOutage(
                        Files.createDirectories(home.resolve("attempt-" + run.number())), run));
    }

    private void aLoginWaitingWhenTheValidatorClosesIsAnOutage(Path home, Rerun.Attempt run) throws Exception {
        var clock = new Clock();
        try (var provider = new OidcAdmissionIntegrationTest.Provider(home);
                var validator = validator(provider, clock);
                var threads = new Threads(1)) {
            String known = token(provider, provider.key);
            validator.verify(known);
            clock.advance(OidcTokenValidator.FRESHNESS);
            var hold = provider.holdKeys();
            var held = run.within(
                    OidcTokenValidator.REQUEST_DEADLINE, OidcAdmissionIntegrationTest.HELD_PAST_REQUEST_DEADLINE);
            validator.refreshIfStale();
            provider.awaitKeyRequests(2);
            var login = attempt(validator, known, threads);
            OidcAdmissionIntegrationTest.awaitLoginsWaitingForKeys(1, List.of(login));
            assertFalse(login.isDone(), "the login did not wait for the fetch in progress");
            validator.close();
            assertInstanceOf(OidcTokenValidator.Unavailable.class, login.get(WaitLimit.SECONDS, TimeUnit.SECONDS));
            assertTrue(hold.held(), "the key endpoint answered");
            // The login ended while the key endpoint was held and before the fetch's own deadline, which is within
            // the fetch's bound: it was the close that ended it.
            held.met();
            assertEquals(2, provider.jwksRequests.get());
        }
    }

    /** Verifies {@code token} on {@code threads}; completes with the refusal, or {@code null} once verified. */
    private static CompletableFuture<Exception> attempt(OidcTokenValidator validator, String token, Executor threads) {
        return CompletableFuture.supplyAsync(
                () -> {
                    try {
                        validator.verify(token);
                        return null;
                    } catch (Exception refused) {
                        return refused;
                    }
                },
                threads);
    }

    /** A failed refresh never extends trust past freshness, never withdraws it, and is retried once per bound. */
    @Test
    void failedRefreshFailsClosedWithoutExtendingOrWithdrawingTrust(@TempDir Path home) throws Exception {
        var clock = new Clock();
        try (var provider = new OidcAdmissionIntegrationTest.Provider(home);
                var validator = validator(provider, clock)) {
            String known = token(provider, provider.key);
            validator.verify(known);
            provider.jwksUnavailable = true;
            clock.advance(OidcTokenValidator.FRESHNESS);
            assertThrows(OidcTokenValidator.Unavailable.class, () -> validator.verify(known));
            assertEquals(2, provider.jwksRequests.get());
            clock.advance(OidcTokenValidator.RETRY.minusNanos(1));
            for (int i = 0; i < 20; i++)
                assertThrows(OidcTokenValidator.Unavailable.class, () -> validator.verify(known));
            validator.refreshIfStale().get(WaitLimit.SECONDS, TimeUnit.SECONDS);
            assertEquals(2, provider.jwksRequests.get(), "no fetch within the retry bound");
            // An outage is not a withdrawal: admitted credentials keep their key.
            assertTrue(validator.trusts(provider.key.getKeyID(), thumbprint(provider.key)));
            clock.advance(Duration.ofNanos(1));
            assertThrows(OidcTokenValidator.Unavailable.class, () -> validator.verify(known));
            assertEquals(3, provider.jwksRequests.get());
            provider.jwksUnavailable = false;
            clock.advance(OidcTokenValidator.RETRY);
            validator.verify(known);
            assertEquals(4, provider.jwksRequests.get());
        }
    }

    /** A background refresh of a stale key set observes a withdrawal without any new login. */
    @Test
    void staleKeySetRefreshObservesWithdrawalWithoutALogin(@TempDir Path home) throws Exception {
        var clock = new Clock();
        try (var provider = new OidcAdmissionIntegrationTest.Provider(home);
                var validator = validator(provider, clock)) {
            var admitted = validator.verify(token(provider, provider.key)).identity();
            provider.published.set(List.of());
            validator.refreshIfStale().get(WaitLimit.SECONDS, TimeUnit.SECONDS);
            assertEquals(1, provider.jwksRequests.get(), "a fresh key set is not refetched");
            clock.advance(OidcTokenValidator.FRESHNESS);
            validator.refreshIfStale().get(WaitLimit.SECONDS, TimeUnit.SECONDS);
            assertEquals(2, provider.jwksRequests.get());
            assertFalse(validator.trusts(admitted.keyId(), admitted.keyThumbprint()));
        }
    }

    /** Concurrent and sequential unknown key IDs cause at most one fetch per retry bound. */
    @Test
    void unknownKeyStormFetchesOncePerBound(@TempDir Path home) throws Exception {
        var clock = new Clock();
        try (var provider = new OidcAdmissionIntegrationTest.Provider(home);
                var validator = validator(provider, clock)) {
            validator.verify(token(provider, provider.key));
            var storm = new ArrayList<String>();
            for (int i = 0; i < 64; i++)
                storm.add(token(
                        provider,
                        new RSAKeyGenerator(2048).keyID("unknown-" + i).generate()));
            var attempts = new ArrayList<CompletableFuture<Exception>>();
            for (var unknown : storm) attempts.add(attempt(validator, unknown, ForkJoinPool.commonPool()));
            for (var attempt : attempts) {
                var refused = attempt.get(WaitLimit.SECONDS, TimeUnit.SECONDS);
                assertInstanceOf(OidcTokenValidator.Rejected.class, refused);
                assertTrue(((OidcTokenValidator.Rejected) refused).unknownKey);
            }
            // The first fetch armed the bound; every unknown key within it is decided without a fetch.
            assertEquals(1, provider.jwksRequests.get());
            clock.advance(OidcTokenValidator.RETRY);
            for (var unknown : storm) assertThrows(OidcTokenValidator.Rejected.class, () -> validator.verify(unknown));
            assertEquals(2, provider.jwksRequests.get());
        }
    }

    private enum Outcome {
        VERIFIED,
        REJECTED,
        EXPIRED
    }

    /** A token issued at {@code iat} and expiring at {@code exp}, in epoch seconds, and what the validator decides. */
    private record TimeCase(String name, long iat, long exp, Outcome expected) {}

    private static String thumbprint(RSAKey key) throws Exception {
        return key.computeThumbprint().toString();
    }

    /** Lifetime, skew and expiry bounds of the frozen profile, at their edges. */
    @Test
    void lifetimeSkewAndExpiryBoundsAreExact(@TempDir Path home) throws Exception {
        var clock = new Clock();
        try (var provider = new OidcAdmissionIntegrationTest.Provider(home);
                var validator = validator(provider, clock)) {
            var base = new HashMap<>(SignedJWT.parse(token(provider, provider.key))
                    .getJWTClaimsSet()
                    .toJSONObject());
            long now = Instant.now().getEpochSecond();
            var cases = List.of(
                    new TimeCase("lifetime 3600", now, now + 3600, Outcome.VERIFIED),
                    new TimeCase("lifetime 3601", now, now + 3601, Outcome.REJECTED),
                    new TimeCase("issued 30 s ahead", now + 30, now + 600, Outcome.VERIFIED),
                    new TimeCase("issued 60 s ahead", now + 60, now + 600, Outcome.REJECTED),
                    new TimeCase("expired 1 s ago", now - 600, now - 1, Outcome.EXPIRED),
                    new TimeCase("expired now", now - 600, now, Outcome.EXPIRED),
                    new TimeCase("expired and overlong", now - 7200, now - 1, Outcome.REJECTED));
            for (var each : cases) {
                var claims = new HashMap<>(base);
                claims.put("iat", each.iat());
                claims.put("exp", each.exp());
                String token = provider.raw(claims, JWSAlgorithm.RS256, "at+jwt", provider.key.getKeyID());
                switch (each.expected()) {
                    case VERIFIED -> validator.verify(token);
                    case REJECTED -> assertThrows(
                            OidcTokenValidator.Rejected.class, () -> validator.verify(token), each.name());
                    case EXPIRED -> assertThrows(
                            OidcTokenValidator.Expired.class, () -> validator.verify(token), each.name());
                }
            }
            // Expiry is told only about a token the configured provider signed.
            var foreign =
                    new RSAKeyGenerator(2048).keyID(provider.key.getKeyID()).generate();
            String forged = provider.token(
                    "trust",
                    "trust",
                    List.of("/db-service"),
                    foreign,
                    Instant.now().minusSeconds(5));
            assertThrows(OidcTokenValidator.Rejected.class, () -> validator.verify(forged));
        }
    }

    /** An executor that a try block can close: the executors of Java 17 are not closeable. */
    static final class Threads extends java.util.concurrent.ThreadPoolExecutor implements AutoCloseable {
        Threads(int size) {
            super(size, size, 0, TimeUnit.MILLISECONDS, new java.util.concurrent.LinkedBlockingQueue<>());
        }

        @Override
        public void close() {
            shutdown();
            try {
                if (!awaitTermination(WaitLimit.SECONDS, TimeUnit.SECONDS)) shutdownNow();
            } catch (InterruptedException interrupted) {
                shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }
}
