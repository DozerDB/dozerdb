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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyOperation;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.SignedJWT;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.ParseException;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import org.neo4j.configuration.Config;
import org.neo4j.configuration.DozerDbSettings;

/** Bounded RFC 9068 RSA access-token profile. No token field selects network endpoints or algorithms. */
final class OidcTokenValidator implements AutoCloseable {
    private static final ObjectMapper JSON = StrictJson.mapper();

    record Verified(AuthenticatedIdentity identity, Set<String> roles) {}

    static final class Rejected extends Exception {
        final boolean purpose;
        /** No key of the configured provider carries the token's key ID; recorded, never told to the client. */
        final boolean unknownKey;
        /**
         * A token the configured provider signed for this database is valid for longer than one hour; the client is
         * told so, as it is told a wrong purpose.
         */
        final boolean lifetime;

        Rejected() {
            this(false);
        }

        Rejected(boolean purpose) {
            this(purpose, false, false);
        }

        private Rejected(boolean purpose, boolean unknownKey, boolean lifetime) {
            this.purpose = purpose;
            this.unknownKey = unknownKey;
            this.lifetime = lifetime;
        }

        static Rejected unknownKey() {
            return new Rejected(false, true, false);
        }

        static Rejected lifetime() {
            return new Rejected(false, false, true);
        }
    }

    /**
     * The token verifies in every respect except that its expiry has passed. Only a token signed by the configured
     * provider for this database is told so; anything else is an invalid credential.
     */
    static final class Expired extends Exception {}

    /** Key trust could not be established from the configured provider; never a verdict on the credential. */
    static final class Unavailable extends Exception {}

    private final String provider;
    private final String issuer;
    private final List<String> audiences;
    private final String usernameClaim;
    private final String groupsClaim;
    private final Map<String, Set<String>> mapping;
    private final TrustedHttpsClient transport;
    private final URI discovery;
    private final boolean groupsSelected;
    private final boolean hardened;
    private final boolean usernameFromUserInfo;
    private final boolean groupsFromUserInfo;
    private URI userInfo;
    /** The key endpoint, once known; read and written only under {@link #refreshing}. */
    private URI jwks;
    /** The last successfully fetched key set, or {@code null} before the first; read without any lock. */
    private volatile KeySet keySet;
    /**
     * Held by the caller fetching the key set, and briefly by each login that waited for that fetch to read its
     * result. Only a login without a fresh key set waits for it, at most {@link #FETCH_BOUND}; transaction starts
     * and trust checks never do, and a background refresh that finds it held skips its round.
     */
    private final ReentrantLock refreshing = new ReentrantLock();
    /** The background refresh last started for a transaction, or a completed one. */
    private final AtomicReference<CompletableFuture<Void>> background =
            new AtomicReference<>(CompletableFuture.completedFuture(null));
    /** Runs background refreshes, one at a time; its thread ends when idle and at {@link #close}. */
    private final ExecutorService refresher =
            new ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), runnable -> {
                var thread = new Thread(runnable, "dozer-oidc-key-refresh");
                thread.setDaemon(true);
                return thread;
            });
    /** Set by {@link #close}; no fetch starts afterwards. */
    private volatile boolean closed;

    private final LongSupplier nanos;
    private final Backoff keyFetch = new Backoff();
    private final Backoff userInfoDiscovery = new Backoff();

    /** A signing key the provider published, with its RFC 7638 thumbprint, which identifies the key material. */
    private record TrustedKey(RSAKey key, String thumbprint) {}

    /** One successfully fetched key set by key ID, and the monotonic time its freshness ends. Immutable. */
    private record KeySet(Map<String, TrustedKey> byId, long freshUntil) {
        boolean freshAt(long now) {
            return now - freshUntil < 0;
        }
    }

    /**
     * How long a failed provider-document fetch is not repeated; logins fail as an outage meanwhile. At least
     * {@link #FETCH_BOUND}, so that no second fetch can start while a login waits for one.
     */
    static final Duration RETRY = Duration.ofSeconds(10);

    /** How long a fetched key set is trusted without a new fetch. */
    static final Duration FRESHNESS = Duration.ofMinutes(5);

    /** How long one provider request may take, its whole body included. */
    static final Duration REQUEST_DEADLINE = Duration.ofSeconds(5);

    /** The longest one key fetch can take: discovery, then the key set, each within {@link #REQUEST_DEADLINE}. */
    static final Duration FETCH_BOUND = REQUEST_DEADLINE.multipliedBy(2);

    /**
     * One provider-document fetch that, once attempted, is not repeated within {@link #RETRY}. Armed only by the
     * fetching caller; read by anyone.
     */
    private static final class Backoff {
        private volatile boolean attempted;
        private volatile long retryAfter;

        /** Whether a fetch may start at {@code now}; a fetch starting arms the bound. */
        boolean ready(long now) {
            return !attempted || now - retryAfter >= 0;
        }

        void arm(long now) {
            attempted = true;
            retryAfter = now + RETRY.toNanos();
        }
    }

    /**
     * @param groupsSelected whether this provider is an authorization source; otherwise its groups claim is never
     *     read and it contributes no roles
     */
    OidcTokenValidator(Config config, OidcSettings settings, boolean groupsSelected) throws Exception {
        this(config, settings, groupsSelected, System::nanoTime);
    }

    /** @param nanos the monotonic clock that times key freshness and fetch retries */
    OidcTokenValidator(Config config, OidcSettings settings, boolean groupsSelected, LongSupplier nanos)
            throws Exception {
        this.nanos = nanos;
        this.groupsSelected = groupsSelected;
        hardened = config.get(DozerDbSettings.security_hardened);
        provider = settings.providerName();
        issuer = config.get(settings.issuer);
        audiences = config.get(settings.audience);
        if (issuer == null || issuer.length() > 2048 || audiences.isEmpty() || audiences.size() > 16)
            throw new IllegalArgumentException(
                    provider + " requires issuer and audience for a database-resource access token");
        endpoint(issuer);
        for (var audience : audiences)
            if (audience.isBlank() || audience.length() > 256)
                throw new IllegalArgumentException(provider + " invalid audience");
        usernameClaim = config.get(settings.username_claim);
        groupsClaim = config.get(settings.groups_claim);
        if (usernameClaim.isBlank()
                || groupsClaim.isBlank()
                || usernameClaim.length() > 128
                || groupsClaim.length() > 128)
            throw new IllegalArgumentException(provider + " invalid claims.username or claims.groups");
        jwks = config.get(settings.jwks_uri) == null ? null : endpoint(config.get(settings.jwks_uri));
        discovery = config.get(settings.well_known_discovery_uri) == null
                ? null
                : endpoint(config.get(settings.well_known_discovery_uri));
        if (jwks == null && discovery == null)
            throw new IllegalArgumentException(provider + " requires jwks_uri or well_known_discovery_uri");
        mapping = mapping(config.get(settings.group_to_role_mapping));
        usernameFromUserInfo = config.get(settings.get_username_from_user_info);
        groupsFromUserInfo = groupsSelected && config.get(settings.get_groups_from_user_info);
        userInfo = config.get(settings.user_info_uri) == null ? null : endpoint(config.get(settings.user_info_uri));
        if ((usernameFromUserInfo || groupsFromUserInfo) && userInfo == null && discovery == null)
            throw new IllegalArgumentException(
                    provider + " reads claims from UserInfo and requires user_info_uri or well_known_discovery_uri");
        transport = new TrustedHttpsClient(config.get(settings.ca_bundle), REQUEST_DEADLINE, 256 * 1024);
    }

    Verified verify(String token) throws Exception {
        if (token.length() > 16384) throw new Rejected();
        SignedJWT jwt;
        JsonNode claims;
        try {
            jwt = SignedJWT.parse(token);
            var header = JSON.readTree(jwt.getHeader().toBase64URL().decode());
            claims = JSON.readTree(jwt.getPayload().toBytes());
            if (!header.isObject()
                    || !claims.isObject()
                    || jwt.getPayload().toBytes().length > 12288
                    || !"RS256".equals(text(header, "alg"))
                    || header.has("jku")
                    || header.has("x5u")
                    || header.has("jwk")
                    || header.has("x5c")
                    || header.has("crit")
                    || header.has("b64")) throw new Rejected();
            // A token without a type is judged, like one of another type, once its signature has verified.
            String type = header.has("typ") ? text(header, "typ") : null;
            var kid = text(header, "kid");
            if (kid.length() > 256) throw new Rejected();
            var trusted = resolve(kid, null);
            if (!jwt.verify(new RSASSAVerifier(trusted.key()))) {
                // The provider may have replaced the material under this key ID. That is learnt as an unknown
                // key ID is: by one fetch within the same bound.
                trusted = resolve(kid, trusted);
                if (!jwt.verify(new RSASSAVerifier(trusted.key()))) throw new Rejected();
            }
            // Purpose guidance is an answer to the configured provider's own token; an unverified
            // header never selects what the client is told.
            if (!"at+jwt".equals(type)) throw new Rejected(true);
            if (!issuer.equals(text(claims, "iss", 2048))) throw new Rejected();
            if (claims.has("typ") && !"Bearer".equals(text(claims, "typ"))) throw new Rejected(true);
            var aud = claims.get("aud");
            Set<String> supplied = aud != null && aud.isTextual() ? Set.of(aud.textValue()) : strings(aud, 16);
            if (supplied.stream().noneMatch(audiences::contains)) throw new Rejected();
            long exp = integer(claims, "exp"), iat = integer(claims, "iat");
            long now = Instant.now().getEpochSecond();
            if (iat > now + 30 || iat >= exp || iat < 0 || exp > 253402300799L) throw new Rejected();
            // Told, like a wrong purpose, only to a token the configured provider signed for this database.
            if (exp - iat > 3600) throw Rejected.lifetime();
            if (claims.has("nbf")) {
                long nbf = integer(claims, "nbf");
                if (nbf < 0 || nbf > now + 30 || nbf >= exp) throw new Rejected();
            }
            String subject = text(claims, "sub");
            // Expiry is told only for an otherwise valid token, and before any UserInfo request is made for it.
            if (exp <= now) {
                if (!usernameFromUserInfo) requireText(claims, usernameClaim);
                throw new Expired();
            }
            // UserInfo is consulted only after the token is verified, for the same subject, and supplies
            // exactly the claims selected for it.
            JsonNode info = usernameFromUserInfo || groupsFromUserInfo ? userInfo(token, subject) : null;
            String username = text(usernameFromUserInfo ? info : claims, usernameClaim);
            Set<String> groups =
                    groupsSelected ? groups((groupsFromUserInfo ? info : claims).get(groupsClaim)) : Set.of();
            var roles = new HashSet<String>();
            for (var group : groups)
                roles.addAll(mapping == null ? Set.of(group) : mapping.getOrDefault(group, Set.of()));
            var digest = MessageDigest.getInstance("SHA-256");
            for (var value : List.of(provider, issuer, subject)) {
                digest.update(value.getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
            }
            var expires = Instant.ofEpochSecond(exp);
            long remaining = Duration.between(Instant.now(), expires).toNanos();
            if (remaining <= 0) throw new Expired();
            var identity = new AuthenticatedIdentity(
                    provider,
                    issuer,
                    subject,
                    username,
                    "oidc:" + HexFormat.of().formatHex(digest.digest()),
                    expires,
                    System.nanoTime() + remaining,
                    kid,
                    trusted.thumbprint(),
                    credentialId(token));
            return new Verified(identity, Set.copyOf(roles));
        } catch (Rejected | Unavailable | Expired decided) {
            throw decided;
        } catch (ParseException | IllegalArgumentException | JsonProcessingException malformed) {
            throw new Rejected();
        }
    }

    /**
     * Opaque marker of one credential instance: distinct tokens of the same identity have distinct markers. It is
     * a one-way digest of the whole token and is never logged or sent.
     */
    private static String credentialId(String token) throws NoSuchAlgorithmException {
        var digest = MessageDigest.getInstance("SHA-256");
        digest.update("dozerdb-oidc-credential".getBytes(StandardCharsets.UTF_8));
        digest.update((byte) 0);
        digest.update(token.getBytes(StandardCharsets.UTF_8));
        return "credential:" + HexFormat.of().formatHex(digest.digest());
    }

    /** {@link #key}, with every failure that is not a verdict on the credential reported as an outage. */
    private TrustedKey resolve(String kid, TrustedKey refused) throws Exception {
        try {
            return key(kid, refused);
        } catch (Rejected | Unavailable | InterruptedException decided) {
            throw decided;
        } catch (Exception failure) {
            // Transport, trust and provider-document failures say nothing about this credential.
            throw new Unavailable();
        }
    }

    /**
     * The trusted key for {@code id}. The key set is fetched when it is not fresh, lacks {@code id}, or holds only
     * the {@code refused} material, which did not verify the token, and the retry bound allows a fetch. One caller
     * fetches at a time. While another caller fetches, a login with a fresh key set decides with it at once; one
     * without a fresh key set waits for that fetch, at most {@link #FETCH_BOUND}, and decides with its result, so
     * a healthy provider is never reported as an outage.
     */
    private TrustedKey key(String id, TrustedKey refused) throws Exception {
        long now = nanos.getAsLong();
        var set = keySet;
        var held = usable(set, id, refused, now);
        if (held != null) return held;
        if (!refreshing.tryLock()) {
            if (fresh(set, now)) throw refusal(set, id, now);
            return awaitFetch(id, refused);
        }
        try {
            now = nanos.getAsLong();
            set = keySet;
            held = usable(set, id, refused, now);
            if (held != null) return held;
            // A throttled refresh without current key trust is an outage; an unknown key under current trust is
            // an invalid credential.
            if (!keyFetch.ready(now)) throw refusal(set, id, now);
            keyFetch.arm(now);
            try {
                refresh();
            } catch (Rejected providerDocument) {
                // A malformed or mismatched provider document is not a verdict on the credential.
                throw new Unavailable();
            }
            var fetched = keySet.byId().get(id);
            if (fetched == null) throw Rejected.unknownKey();
            return fetched;
        } finally {
            refreshing.unlock();
        }
    }

    /**
     * Waits for the fetch another caller is making, at most {@link #FETCH_BOUND}, then decides with the key set it
     * left. Only a fetch that failed, or did not end within its bound, makes this an outage. A waiter never fetches
     * itself, so a login waits for at most one fetch.
     */
    private TrustedKey awaitFetch(String id, TrustedKey refused) throws Exception {
        if (!refreshing.tryLock(FETCH_BOUND.toNanos(), TimeUnit.NANOSECONDS)) throw new Unavailable();
        try {
            long now = nanos.getAsLong();
            var set = keySet;
            var held = usable(set, id, refused, now);
            if (held != null) return held;
            throw refusal(set, id, now);
        } finally {
            refreshing.unlock();
        }
    }

    private static boolean fresh(KeySet set, long now) {
        return set != null && set.freshAt(now);
    }

    /** The key held for {@code id} when the set is fresh and the key is not the {@code refused} material. */
    private static TrustedKey usable(KeySet set, String id, TrustedKey refused, long now) {
        if (!fresh(set, now)) return null;
        var held = set.byId().get(id);
        return held == null || held.equals(refused) ? null : held;
    }

    /**
     * Why a token is refused without a further fetch: no fresh set is an outage; a fresh set without usable
     * material for {@code id} refuses the token.
     */
    private static Exception refusal(KeySet set, String id, long now) {
        if (!fresh(set, now)) return new Unavailable();
        if (!set.byId().containsKey(id)) return Rejected.unknownKey();
        return new Rejected();
    }

    /** Whether the key set needs a fetch at {@code now} and the retry bound allows one. */
    private boolean refreshDue(long now) {
        return !fresh(keySet, now) && keyFetch.ready(now);
    }

    /**
     * Whether the key material that signed an admitted credential, named by its key ID and identified by its RFC
     * 7638 thumbprint, is still in the provider's last successfully fetched key set. Material the provider
     * replaced under the same key ID is not. A fetch that fails leaves the set unchanged: an outage is not a
     * withdrawal. Never blocks or fetches.
     */
    boolean trusts(String keyId, String thumbprint) {
        var set = keySet;
        var held = set == null ? null : set.byId().get(keyId);
        return held != null && held.thumbprint().equals(thumbprint);
    }

    /**
     * Starts a background fetch of the key set when its freshness has ended and the retry bound allows one, so
     * that a withdrawal is observed without waiting for a new login. Returns at once with the refresh in progress,
     * or a completed one when none is needed; production callers never wait for it, and only tests use the
     * returned future. A failed fetch keeps the current set and its retry bound. Nothing starts after
     * {@link #close}.
     */
    CompletableFuture<Void> refreshIfStale() {
        var current = background.get();
        if (closed || !current.isDone() || !refreshDue(nanos.getAsLong())) return current;
        var started = new CompletableFuture<Void>();
        if (!background.compareAndSet(current, started)) return background.get();
        try {
            refresher.execute(() -> {
                try {
                    refreshInBackground();
                } finally {
                    started.complete(null);
                }
            });
        } catch (RejectedExecutionException closedMeanwhile) {
            started.complete(null);
        }
        return started;
    }

    private void refreshInBackground() {
        // A login already fetching makes this refresh unnecessary.
        if (!refreshing.tryLock()) return;
        try {
            long now = nanos.getAsLong();
            if (!refreshDue(now)) return;
            keyFetch.arm(now);
            refresh();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception unavailable) {
            // Unchanged trust; the next login or check after the retry bound tries again.
        } finally {
            refreshing.unlock();
        }
    }

    private JsonNode userInfo(String token, String subject) throws Exception {
        URI endpoint = userInfoEndpoint();
        TrustedHttpsClient.Response response;
        try {
            response = transport.fetch(endpoint, "Bearer " + token);
        } catch (IOException failure) {
            throw new Unavailable();
        }
        // The provider refusing its own token is a verdict on the credential; anything else is an outage.
        if (response.status() == 401 || response.status() == 403) throw new Rejected();
        if (response.status() != 200
                || !response.contentType().toLowerCase(Locale.ROOT).matches("application/json\\s*(;.*)?"))
            throw new Unavailable();
        JsonNode document;
        try {
            document = JSON.readTree(response.body());
        } catch (JsonProcessingException malformed) {
            throw new Unavailable();
        }
        if (document == null || !document.isObject()) throw new Unavailable();
        if (!subject.equals(text(document, "sub"))) throw new Rejected();
        return document;
    }

    private synchronized URI userInfoEndpoint() throws Exception {
        if (userInfo != null) return userInfo;
        long now = nanos.getAsLong();
        // Like a key refresh, a failed discovery is not repeated by every login within the retry bound.
        if (!userInfoDiscovery.ready(now)) throw new Unavailable();
        userInfoDiscovery.arm(now);
        try {
            var document = JSON.readTree(transport.get(discovery));
            if (document == null || !document.isObject() || !issuer.equals(text(document, "issuer")))
                throw new Rejected();
            URI candidate = endpoint(text(document, "userinfo_endpoint", 2048));
            if (!sameOrigin(candidate, discovery)) throw new Rejected();
            userInfo = candidate;
            return candidate;
        } catch (Rejected | IllegalArgumentException | IOException unusable) {
            // As for key discovery: a provider document that is unreachable, names another issuer or names no
            // usable endpoint is an outage, never a verdict on the credential.
            throw new Unavailable();
        }
    }

    private static boolean sameOrigin(URI candidate, URI trusted) {
        return candidate.getHost().equalsIgnoreCase(trusted.getHost()) && candidate.getPort() == trusted.getPort();
    }

    /**
     * Fetches the key set; only under {@link #refreshing}, and never after {@link #close}. A failure leaves the
     * current set unchanged.
     */
    private void refresh() throws Exception {
        if (closed) throw new IllegalStateException("OIDC token validator closed");
        if (jwks == null) {
            var document = JSON.readTree(transport.get(discovery));
            if (!issuer.equals(text(document, "issuer"))) throw new Rejected();
            URI candidate = endpoint(text(document, "jwks_uri", 2048));
            if (!sameOrigin(candidate, discovery))
                throw new IllegalArgumentException(
                        "Discovery JWKS must share its trusted origin; configure jwks_uri explicitly otherwise");
            jwks = candidate;
        }
        byte[] body = transport.get(jwks);
        JSON.readTree(body); // Reject duplicate keys before Nimbus parses the same bounded document.
        var set = JWKSet.parse(new String(body, StandardCharsets.UTF_8));
        if (set.getKeys().size() > 64) throw new Rejected();
        var trusted = new HashMap<String, TrustedKey>();
        var ids = new HashSet<String>();
        for (var key : set.getKeys()) {
            if (key.getKeyID() == null || !ids.add(key.getKeyID())) throw new Rejected();
            if (key instanceof RSAKey rsa
                    && !rsa.isPrivate()
                    && rsa.size() >= 2048
                    && rsa.size() <= 8192
                    && (rsa.getKeyUse() == null || KeyUse.SIGNATURE.equals(rsa.getKeyUse()))
                    && (rsa.getAlgorithm() == null || JWSAlgorithm.RS256.equals(rsa.getAlgorithm()))
                    && (rsa.getKeyOperations() == null || rsa.getKeyOperations().equals(Set.of(KeyOperation.VERIFY))))
                trusted.put(
                        rsa.getKeyID(),
                        new TrustedKey(rsa, rsa.computeThumbprint().toString()));
        }
        keySet = new KeySet(Map.copyOf(trusted), nanos.getAsLong() + FRESHNESS.toNanos());
    }

    private static long integer(JsonNode node, String field) throws Rejected {
        var value = node.get(field);
        if (value == null || !value.isIntegralNumber() || !value.canConvertToLong()) throw new Rejected();
        return value.longValue();
    }

    private String text(JsonNode node, String field) throws Rejected {
        return text(node, field, 256);
    }

    /** Refuses the token unless {@code field} holds text within the bounds {@link #text} reads. */
    private void requireText(JsonNode node, String field) throws Rejected {
        text(node, field);
    }

    private String text(JsonNode node, String field, int bound) throws Rejected {
        var value = node.get(field);
        if (value == null
                || !value.isTextual()
                || value.textValue().isBlank()
                || value.textValue().length() > bound
                || refused(value.textValue())) throw new Rejected();
        return value.textValue();
    }

    /**
     * Whether a claim or provider document value holds a character it may not hold. A C0 control or DEL never is
     * accepted. The characters {@link OperatorText} escapes are accepted, as Neo4j accepts them (a name in a
     * right-to-left script may carry direction marks), and written escaped wherever an operator reads them; the
     * hardened profile refuses a token that holds one.
     */
    private boolean refused(String text) {
        return text.chars().anyMatch(c -> c < 32 || c == 127 || (hardened && OperatorText.changesLine(c)));
    }

    /** The documented groups claim: one string or a list of strings, verified and bounded either way. */
    private Set<String> groups(JsonNode value) throws Rejected {
        if (value != null && value.isTextual()) {
            var single = JsonNodeFactory.instance.arrayNode().add(value.textValue());
            return strings(single, 128);
        }
        return strings(value, 128);
    }

    private Set<String> strings(JsonNode value, int bound) throws Rejected {
        if (value == null || !value.isArray() || value.size() > bound) throw new Rejected();
        var result = new HashSet<String>();
        for (var entry : value) {
            if (!entry.isTextual()
                    || entry.textValue().isBlank()
                    || entry.textValue().length() > 256
                    || refused(entry.textValue())
                    || !result.add(entry.textValue())) throw new Rejected();
        }
        return Set.copyOf(result);
    }

    private static URI endpoint(String input) {
        var uri = URI.create(input);
        if (!"https".equalsIgnoreCase(uri.getScheme())
                || uri.getHost() == null
                || uri.getUserInfo() != null
                || uri.getFragment() != null)
            throw new IllegalArgumentException("OIDC endpoints require trusted HTTPS without userinfo or fragment");
        return uri;
    }

    private static Map<String, Set<String>> mapping(String input) {
        if (input == null) return null;
        if (input.length() > 16384) throw new IllegalArgumentException("OIDC group mapping exceeds bound");
        var result = new HashMap<String, Set<String>>();
        if (input.isBlank()) return Map.of();
        for (var entry : input.split(";", -1)) {
            var pair = entry.split("=", -1);
            if (pair.length != 2) throw new IllegalArgumentException("OIDC group mapping requires group=role1,role2");
            String group = unquote(pair[0]);
            var roles = new HashSet<String>();
            for (var role : pair[1].split(",", -1)) roles.add(unquote(role));
            if (group.isBlank()
                    || group.length() > 256
                    || roles.stream().anyMatch(role -> !role.matches("[a-zA-Z0-9_]{1,128}"))
                    || result.putIfAbsent(group, Set.copyOf(roles)) != null
                    || result.size() > 128)
                throw new IllegalArgumentException("Invalid or duplicate OIDC group mapping");
        }
        return Map.copyOf(result);
    }

    private static String unquote(String value) {
        value = value.trim();
        return value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")
                ? value.substring(1, value.length() - 1)
                : value;
    }

    /**
     * Stops key refreshes: no fetch starts afterwards, and a background fetch in progress is interrupted and
     * awaited, at most {@link #FETCH_BOUND}, before the transport closes.
     */
    @Override
    public void close() {
        closed = true;
        refresher.shutdownNow();
        try {
            refresher.awaitTermination(FETCH_BOUND.toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            // A refresh drained before it started never runs; its future ends here.
            background.get().complete(null);
            transport.close();
        }
    }
}
