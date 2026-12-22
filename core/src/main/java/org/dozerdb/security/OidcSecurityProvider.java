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

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;
import org.neo4j.configuration.Config;
import org.neo4j.configuration.DozerDbSettings;
import org.neo4j.graphdb.security.AuthProviderFailedException;
import org.neo4j.graphdb.security.AuthTokenExpiredException;
import org.neo4j.graphdb.security.AuthorizationViolationException;
import org.neo4j.internal.kernel.api.connectioninfo.ClientConnectionInfo;
import org.neo4j.internal.kernel.api.security.*;
import org.neo4j.kernel.api.security.AuthManager;
import org.neo4j.kernel.api.security.AuthToken;
import org.neo4j.kernel.api.security.exception.InvalidAuthTokenException;
import org.neo4j.kernel.api.security.provider.SecurityProvider;
import org.neo4j.kernel.database.PrivilegeDatabaseReference;
import org.neo4j.kernel.impl.query.clientconnection.HttpConnectionInfo;
import org.neo4j.server.security.auth.BasicLoginContext;

/** Explicit provider dispatch. A selected external failure never becomes a native password attempt. */
public final class OidcSecurityProvider extends org.neo4j.kernel.lifecycle.LifecycleAdapter
        implements SecurityProvider {
    private final Map<String, OidcTokenValidator> providers = new HashMap<>();
    private final boolean nativeEnabled;
    private final boolean nativeAuthorization;
    private final boolean requireLocalUser;
    private final SecurityProvider nativeProvider;
    private final NativePolicy policy;
    private final String home;
    private final ProviderEvents events;
    private final AuthManager manager = new AuthManager() {
        @Override
        public LoginContext impersonate(LoginContext original, String user) {
            if (original instanceof CredentialProvenance)
                throw AuthorizationViolationException.permissionDeniedForbidden();
            return nativeProvider.authManager().impersonate(original, user);
        }

        @Override
        public LoginContext login(Map<String, Object> token, ClientConnectionInfo connection)
                throws InvalidAuthTokenException {
            String selected = token.get("realm") instanceof String realm ? realm : "";
            // Native owns its whole attempt: its result, its diagnostics and its single security event leave
            // here untouched, and it clears the credentials itself.
            if (nativeEnabled
                    && "basic".equals(token.get("scheme"))
                    && (selected.isEmpty() || selected.equals("native")))
                return nativeProvider.authManager().login(token, connection);
            String provider = selected;
            try {
                String scheme = AuthToken.safeCast("scheme", token);
                // The Query API forwards the HTTP authorization scheme as written in the header ("Bearer").
                if (scheme.equalsIgnoreCase("bearer")) {
                    scheme = "bearer";
                }
                // A native realm with native authentication disabled is refused, never re-dispatched.
                if (scheme.equals("basic") && selected.equals("native")) throw new OidcTokenValidator.Rejected();
                if (providers.isEmpty())
                    throw InvalidAuthTokenException.unsupportedAuthenticationToken(
                            ": this server accepts native Basic authentication with an empty or native realm only");
                // Dispatch contract: bearer, or Basic carrying the access token as its credentials, reaches
                // exactly one configured provider, named by the realm. Without a realm only a chain whose sole
                // candidate is one external provider selects it; realm-less Basic beside native is native's.
                // The Basic principal never selects or names the identity.
                if (!scheme.equals("bearer") && !scheme.equals("basic"))
                    throw InvalidAuthTokenException.unsupportedAuthenticationToken(
                            ": use bearer, or Basic with realm oidc-<provider>, carrying an access token");
                if (selected.isEmpty()) {
                    if (providers.size() != 1)
                        throw InvalidAuthTokenException.unsupportedAuthenticationToken(
                                ": an access token requires an explicit oidc-<provider> realm when multiple providers are configured");
                    provider = providers.keySet().iterator().next();
                }
                var validator = providers.get(provider);
                if (validator == null) throw new OidcTokenValidator.Rejected();
                byte[] credentials = AuthToken.safeCastCredentials("credentials", token);
                if (credentials.length > 16384) throw new OidcTokenValidator.Rejected();
                String encoded = new String(credentials, StandardCharsets.UTF_8);
                var verified = validator.verify(encoded);
                Admitted admitted;
                try {
                    admitted = admit(verified);
                } catch (LocalUserRefused refused) {
                    // A verified identity without an active linked local user: the identity is recorded, the
                    // client learns only that authentication failed.
                    evidence(
                            ProviderEvents.Action.AUTHENTICATION_FAILURE,
                            ProviderEvents.Reason.ACCESS_DENIED,
                            provider,
                            verified.identity(),
                            null,
                            connection,
                            null);
                    return new BasicLoginContext(null, AuthenticationResult.FAILURE, connection);
                }
                evidence(
                        ProviderEvents.Action.AUTHENTICATION_SUCCESS,
                        ProviderEvents.Reason.AUTHENTICATED,
                        provider,
                        verified.identity(),
                        admitted,
                        connection,
                        null);
                return new ExternalLogin(
                        verified, new AdmittedCredential(verified.identity(), validator), admitted.name(), connection);
            } catch (OidcTokenValidator.Expired expired) {
                evidence(
                        ProviderEvents.Action.AUTHENTICATION_FAILURE,
                        ProviderEvents.Reason.TOKEN_EXPIRED,
                        provider,
                        null,
                        null,
                        connection,
                        null);
                // Bolt clients renew on this status. The HTTP authentication filter has no answer for it, so an
                // HTTP request keeps the plain 401 of an invalid credential.
                if (isHttp(connection)) return new BasicLoginContext(null, AuthenticationResult.FAILURE, connection);
                throw AuthTokenExpiredException.authTokenExpired();
            } catch (OidcTokenValidator.Rejected failure) {
                evidence(
                        ProviderEvents.Action.AUTHENTICATION_FAILURE,
                        failure.unknownKey ? ProviderEvents.Reason.UNKNOWN_KEY : ProviderEvents.Reason.INVALID_TOKEN,
                        provider,
                        null,
                        null,
                        connection,
                        null);
                if (failure.purpose)
                    throw InvalidAuthTokenException.unsupportedAuthenticationToken(
                            ": OIDC database credentials require access_token with signed at+jwt purpose and database-resource audience; ID-token credential mode is unsupported. Obtain a database access token; separate Browser ID-token display/session use remains allowed.");
                if (failure.lifetime)
                    throw InvalidAuthTokenException.unsupportedAuthenticationToken(
                            ": OIDC database credentials may be valid for at most one hour: exp - iat must not exceed 3600 seconds. Configure an access-token lifetime of one hour or less at the provider.");
                return new BasicLoginContext(null, AuthenticationResult.FAILURE, connection);
            } catch (InvalidAuthTokenException failure) {
                evidence(
                        ProviderEvents.Action.AUTHENTICATION_FAILURE,
                        ProviderEvents.Reason.INVALID_TOKEN,
                        provider,
                        null,
                        null,
                        connection,
                        null);
                throw failure;
            } catch (Exception unavailable) {
                if (unavailable instanceof InterruptedException)
                    Thread.currentThread().interrupt();
                evidence(
                        ProviderEvents.Action.TRUST_FAILURE,
                        ProviderEvents.Reason.PROVIDER_UNAVAILABLE,
                        provider,
                        null,
                        null,
                        connection,
                        null);
                throw AuthProviderFailedException.internalError(
                        "OIDC provider unavailable",
                        "Authentication could not be completed; inspect security evidence.");
            } finally {
                AuthToken.clearCredentials(token);
            }
        }
    };

    public OidcSecurityProvider(
            Config config,
            SecurityProvider nativeProvider,
            NativePolicy policy,
            String home,
            ProviderEvents events,
            org.neo4j.logging.InternalLog log) {
        this.nativeProvider = nativeProvider;
        this.policy = policy;
        this.home = home;
        this.events = events;
        List<String> authentication = config.get(DozerDbSettings.authentication_providers);
        List<String> authorization = config.get(DozerDbSettings.authorization_providers);
        nativeEnabled = authentication.contains("native");
        nativeAuthorization = authorization.contains("native");
        requireLocalUser = config.get(DozerDbSettings.require_local_user);
        if (authentication.isEmpty()
                || authorization.isEmpty()
                || new java.util.HashSet<>(authentication).size() != authentication.size()
                || new java.util.HashSet<>(authorization).size() != authorization.size())
            throw new IllegalArgumentException(
                    "dbms.security.authentication_providers and dbms.security.authorization_providers must be nonempty and unique");
        if (nativeEnabled && !authorization.contains("native"))
            throw new IllegalArgumentException(
                    "dbms.security.authorization_providers: native authentication requires native authorization; include native or remove native from dbms.security.authentication_providers");
        var groups = config.getGroups(OidcSettings.class);
        try {
            for (var name : authentication) {
                if (name.equals("native")) continue;
                var settings = OidcSettings.named(groups, name);
                if (settings == null) throw new IllegalArgumentException("Unknown authentication provider " + name);
                // Every external identity needs a role source: its own groups, or a linked local user's
                // native roles. Native roles never reach an unlinked identity, by name or otherwise.
                if (!authorization.contains(name) && !(requireLocalUser && nativeAuthorization))
                    throw new IllegalArgumentException(
                            name
                                    + " is not in dbms.security.authorization_providers; add it to take roles from its groups claim, or set dbms.security.require_local_user=true with native authorization to take roles from linked local users");
                if (config.get(settings.client_id) != null)
                    log.warn("dbms.security.oidc." + settings.name()
                            + ".client_id has no effect: it is documented as unused and no authorized-party check "
                            + "derives from it. Configure the database resource as audience and the Browser client ID "
                            + "as the client_id entry of params.");
                providers.put(name, new OidcTokenValidator(config, settings, authorization.contains(name)));
            }
            for (var name : authorization)
                if (!name.equals("native") && !providers.containsKey(name))
                    throw new IllegalArgumentException(
                            "Unknown authorization provider " + name
                                    + "; an OIDC provider authorizes only identities it authenticates, so it must also be in dbms.security.authentication_providers");
        } catch (Exception failure) {
            providers.values().forEach(OidcTokenValidator::close);
            throw new IllegalArgumentException("Invalid OIDC provider configuration: " + failure.getMessage(), failure);
        }
    }

    @Override
    public AuthManager authManager() {
        return manager;
    }

    @Override
    public AuthManager inClusterAuthManager() {
        return new RoutingConnectorRefusal(events);
    }

    @Override
    public AuthManager domainSocketAuthManager() {
        return manager;
    }

    @Override
    public void shutdown() {
        providers.values().forEach(OidcTokenValidator::close);
    }

    /** The local identity and authority an admitted external identity acts with. */
    private record Admitted(String name, String home, NativePolicy.Snapshot snapshot) {}

    /** No active local user is linked to this verified identity although the configuration requires one. */
    private static final class LocalUserRefused extends Exception {}

    /**
     * Without required local users the external identity acts under its provider-qualified name and principal and
     * the roles its provider selected, so no name-based check takes it for a local user or for another provider's
     * identity. With them, it acts as the local user explicitly linked to this provider and identifier: that
     * user's name, status and home database, plus its native roles when native authorization is configured.
     * Resolved again for every authorization, so link, status and role changes apply.
     */
    private Admitted admit(OidcTokenValidator.Verified verified) throws LocalUserRefused {
        var identity = verified.identity();
        if (!requireLocalUser)
            return new Admitted(
                    identity.qualifiedName(), home, policy.externalSnapshot(identity.principalId(), verified.roles()));
        var linked = policy.linked(identity.provider(), identity.username(), verified.roles(), nativeAuthorization);
        if (linked == null || linked.suspended()) throw new LocalUserRefused();
        return new Admitted(linked.name(), linked.home() == null ? home : linked.home(), linked.snapshot());
    }

    private void evidence(
            ProviderEvents.Action action,
            ProviderEvents.Reason reason,
            String provider,
            AuthenticatedIdentity identity,
            Admitted admitted,
            ClientConnectionInfo connection,
            String database) {
        String name = admitted != null ? admitted.name() : identity == null ? null : identity.qualifiedName();
        evidence(
                action,
                reason,
                provider,
                identity,
                admitted,
                new AbstractSecurityLog.ContextInfo(connection, database, name, name));
    }

    /** As above, with the names the event carries given by {@code context}. */
    private void evidence(
            ProviderEvents.Action action,
            ProviderEvents.Reason reason,
            String provider,
            AuthenticatedIdentity identity,
            Admitted admitted,
            AbstractSecurityLog.ContextInfo context) {
        events.record(
                action,
                reason,
                providers.containsKey(provider) ? provider : "unselected",
                null,
                context,
                identity == null
                        ? null
                        : new ProviderEvents.Principal(
                                identity.principalId(),
                                admitted == null || admitted.snapshot().principalId() == null
                                        ? identity.principalId()
                                        : admitted.snapshot().principalId(),
                                admitted == null ? -1 : admitted.snapshot().revision(),
                                admitted == null ? null : admitted.snapshot().roles()));
    }

    /** Community's HTTP connectors describe every request with this type; Bolt never does. */
    private static boolean isHttp(ClientConnectionInfo connection) {
        return connection instanceof HttpConnectionInfo;
    }

    /** A verified external credential and the provider validator that decides whether its signing key is trusted. */
    private record AdmittedCredential(AuthenticatedIdentity identity, OidcTokenValidator validator) {
        /** Whether the provider still publishes the key material that signed this credential. Never blocks. */
        boolean keyTrusted() {
            return validator.trusts(identity.keyId(), identity.keyThumbprint());
        }

        /**
         * Starts a background refresh of the provider's key set once it is no longer fresh, so that a withdrawal of
         * this credential's key is observed without a new login. Never blocks.
         */
        void refreshIfStale() {
            validator.refreshIfStale();
        }

        /**
         * Why this credential no longer authorizes: its expiry, then a withdrawal of the key material that signed
         * it; {@code null} while it still does.
         */
        ProviderEvents.Reason ended() {
            if (identity.credentialExpired()) return ProviderEvents.Reason.TOKEN_EXPIRED;
            if (!keyTrusted()) return ProviderEvents.Reason.KEY_WITHDRAWN;
            return null;
        }

        /** What the client is told for {@link #ended()}: expiry so that it renews, a withdrawn key as unauthorized. */
        static RuntimeException refusal(ProviderEvents.Reason ended) {
            return ended == ProviderEvents.Reason.TOKEN_EXPIRED
                    ? AuthTokenExpiredException.authTokenExpired()
                    : AuthorizationViolationException.permissionDeniedUnauthorized();
        }
    }

    private final class ExternalLogin extends LoginContext implements CredentialProvenance {
        private final OidcTokenValidator.Verified verified;
        private final AdmittedCredential credential;

        ExternalLogin(
                OidcTokenValidator.Verified verified,
                AdmittedCredential credential,
                String name,
                ClientConnectionInfo connection) {
            super(new ExternalSubject(name), connection);
            this.verified = verified;
            this.credential = credential;
        }

        @Override
        public AuthenticatedIdentity authenticatedIdentity() {
            return verified.identity();
        }

        @Override
        public SecurityContext authorize(
                IdLookup lookup, PrivilegeDatabaseReference database, AbstractSecurityLog log, long evaluationTime) {
            var identity = authenticatedIdentity();
            // A connection outlives logins: observe a key withdrawal once the key set is no longer fresh. The
            // refresh runs in the background; this transaction decides with the current trust.
            credential.refreshIfStale();
            var ended = credential.ended();
            if (ended != null) {
                String name = subject().executingUser();
                evidence(
                        ProviderEvents.Action.AUTHORIZATION_DENIED,
                        ended,
                        identity.provider(),
                        identity,
                        null,
                        new AbstractSecurityLog.ContextInfo(connectionInfo(), database.name(), name, name));
                throw AdmittedCredential.refusal(ended);
            }
            try {
                Admitted admitted;
                try {
                    admitted = admit(verified);
                } catch (LocalUserRefused refused) {
                    throw AuthorizationViolationException.permissionDeniedUnauthorized();
                }
                // A renamed or re-linked local user is a different name than this connection authenticated
                // as: the client must authenticate again rather than carry the old name forward.
                if (!admitted.name().equals(subject().executingUser()))
                    throw AuthorizationViolationException.permissionDeniedUnauthorized();
                var snapshot = admitted.snapshot();
                if (!canAccess(snapshot, database.name(), admitted.home()))
                    throw AuthorizationViolationException.permissionDeniedForbidden();
                return new ExternalContext(
                        subject(),
                        new ProviderConnectionInfo(connectionInfo(), identity, snapshot.revision(), snapshot.roles()),
                        database.name(),
                        snapshot,
                        credential,
                        admitted.home(),
                        new NativeAccessMode(snapshot, lookup, database.name(), admitted.home()),
                        null,
                        null,
                        null,
                        null);
            } catch (AuthorizationViolationException denied) {
                // Named as the connection was admitted: the linked local user's name, or the qualified name.
                String name = subject().executingUser();
                evidence(
                        ProviderEvents.Action.AUTHORIZATION_DENIED,
                        ProviderEvents.Reason.ACCESS_DENIED,
                        identity.provider(),
                        identity,
                        null,
                        new AbstractSecurityLog.ContextInfo(connectionInfo(), database.name(), name, name));
                throw denied;
            }
        }
    }

    private record ExternalSubject(String executingUser) implements AuthSubject {
        @Override
        public AuthenticationResult getAuthenticationResult() {
            return AuthenticationResult.SUCCESS;
        }

        @Override
        public boolean hasUsername(String username) {
            return executingUser.equals(username);
        }

        @Override
        public boolean nativelyAuthenticated() {
            return false;
        }
    }

    private static boolean canAccess(NativePolicy.Snapshot snapshot, String database, String home) {
        return database.equals("system")
                || snapshot.permission(PrivilegeAction.ACCESS, database, home) == PermissionState.EXPLICIT_GRANT;
    }

    private final class ExternalContext extends SecurityContext
            implements CredentialProvenance, PolicyProvenance, LeasedSecurityContext {
        private final NativePolicy.Snapshot snapshot;
        private final AdmittedCredential credential;
        private final String home;
        private final AccessMode procedureAuthority;
        private final AdminAccessMode admin;
        private final AuthorizationLease.Origin origin;
        private final AuthorizationLease lease;

        ExternalContext(
                AuthSubject subject,
                ClientConnectionInfo connection,
                String database,
                NativePolicy.Snapshot snapshot,
                AdmittedCredential credential,
                String home,
                AccessMode mode,
                AccessMode procedureAuthority,
                AdminAccessMode admin,
                AuthorizationLease.Origin origin,
                AuthorizationLease lease) {
            super(subject, mode, connection, database);
            this.snapshot = snapshot;
            this.credential = credential;
            this.home = home;
            this.procedureAuthority = procedureAuthority == null ? mode : procedureAuthority;
            this.admin = admin;
            this.origin = origin;
            this.lease = lease;
        }

        /** Admission binds this exact external origin; no native account or name lookup is consulted. */
        @Override
        public SecurityContext forTransaction(
                UUID databaseId, long sequence, Runnable cancellation, long deadlineNanos, LongSupplier clock) {
            if (lease != null) deadlineNanos = Math.min(deadlineNanos, lease.deadlineNanos());
            if (origin != null) deadlineNanos = Math.min(deadlineNanos, origin.deadlineNanos());
            // The origin carries the bound of its transaction's own timeout. The credential's deadline is not part
            // of it: every lease takes that from the credential itself, here and in each derived admission, so a
            // derived transaction that reaches it is ended as token-expired and not as timed out.
            long transactionBound = deadlineNanos;
            // The lease clock is read first, so converting the remaining credential budget into
            // its domain can only shorten the bound, never extend the credential.
            long leaseNow = clock.getAsLong();
            long remaining = credential.identity().credentialRemainingNanos();
            if (remaining <= 0) throw AuthTokenExpiredException.authTokenExpired();
            if (!credential.keyTrusted()) throw AuthorizationViolationException.permissionDeniedUnauthorized();
            long credentialDeadline = leaseNow > Long.MAX_VALUE - remaining ? Long.MAX_VALUE : leaseNow + remaining;
            deadlineNanos = Math.min(deadlineNanos, credentialDeadline);
            // The origin is this one credential instance, not the identity: a renewed token is a new origin.
            var admittedOrigin = origin == null
                    ? new AuthorizationLease.Origin(
                            UUID.randomUUID(),
                            snapshot.principalId(),
                            subject().authenticatedUser(),
                            subject().executingUser(),
                            credential.identity().credentialId(),
                            snapshot.revision(),
                            snapshot.dependencies(),
                            databaseId,
                            transactionBound)
                    : origin;
            var admitted = new AuthorizationLease(
                            policy,
                            admittedOrigin,
                            databaseId,
                            sequence,
                            cancellation,
                            deadlineNanos,
                            clock,
                            new AuthorizationLease.Credential(credentialDeadline, credential::keyTrusted))
                    .continuingFrom(lease);
            return new ExternalContext(
                    subject(),
                    connectionInfo(),
                    database(),
                    snapshot,
                    credential,
                    home,
                    this.mode,
                    procedureAuthority,
                    admin,
                    admittedOrigin,
                    admitted);
        }

        @Override
        public AuthorizationLease lease() {
            return lease;
        }

        @Override
        public AuthorizationLease.Origin origin() {
            return origin;
        }

        /**
         * The admitted mode is immutable and is handed out only while the authorization lasts: every kernel read
         * and every step of an open cursor asks for it, including those that make no other check. This class's
         * own derivations read the field, so they keep comparing the same object.
         */
        @Override
        public AccessMode mode() {
            if (lease != null) lease.assertModeAvailable();
            return mode;
        }

        /** Used in refusal messages and logs, also for an authorization that has ended. */
        @Override
        public String description() {
            return org.neo4j.messages.MessageUtil.withUser(subject().executingUser(), mode.name());
        }

        @Override
        public SecurityContext authorize(
                IdLookup lookup, PrivilegeDatabaseReference database, AbstractSecurityLog log, long evaluationTime) {
            if (lease != null) lease.assertDerivationAllowed();
            var ended = credential.ended();
            if (ended != null) throw AdmittedCredential.refusal(ended);
            // A lease has just made this check from the same dependencies, and remembers how far it got.
            if (lease == null && policy.changedSince(snapshot.revision(), snapshot.dependencies()))
                throw AuthorizationViolationException.permissionDeniedUnauthorized();
            if (!canAccess(snapshot, database.name(), home))
                throw AuthorizationViolationException.permissionDeniedForbidden();
            AccessMode authority = new NativeAccessMode(snapshot, lookup, database.name(), home);
            AccessMode rebound = org.neo4j.kernel.impl.api.security.AuthorizationModeRebinder.rebind(
                    mode, procedureAuthority, authority);
            if (mode != procedureAuthority) rebound = new NativeProcedureAccessMode(rebound, authority);
            return new ExternalContext(
                    subject(),
                    connectionInfo(),
                    database.name(),
                    snapshot,
                    credential,
                    home,
                    rebound,
                    authority,
                    admin,
                    origin,
                    lease);
        }

        @Override
        public AuthenticatedIdentity authenticatedIdentity() {
            return credential.identity();
        }

        @Override
        public String principalId() {
            return snapshot.principalId();
        }

        @Override
        public long policyRevision() {
            return snapshot.revision();
        }

        @Override
        public Set<String> roles() {
            return snapshot.roles();
        }

        @Override
        public PermissionState allowExecuteAdminProcedure(int id) {
            return mode().allowsExecuteProcedure(id).restrict(mode().shouldBoostProcedure(id));
        }

        @Override
        public PermissionState allowsAdminAction(AdminActionOnResource action) {
            return admin == null ? snapshot.adminPermission(action, home) : admin.allows(action);
        }

        @Override
        public DatabaseAccessMode databaseAccessMode() {
            return new DatabaseAccessMode() {
                @Override
                public boolean canSeeDatabase(org.neo4j.kernel.database.DatabaseReference db) {
                    return canAccess(snapshot, db.name(), home);
                }

                @Override
                public boolean canAccessDatabase(org.neo4j.kernel.database.DatabaseReference db) {
                    return canAccess(snapshot, db.name(), home);
                }
            };
        }

        @Override
        public SecurityContext withMode(AccessMode mode) {
            var derived = mode instanceof org.neo4j.kernel.impl.api.security.RestrictedAccessMode
                            || mode instanceof org.neo4j.kernel.impl.api.security.OverriddenAccessMode
                    ? new NativeProcedureAccessMode(mode, procedureAuthority)
                    : mode;
            return new ExternalContext(
                    subject(),
                    connectionInfo(),
                    database(),
                    snapshot,
                    credential,
                    home,
                    derived,
                    procedureAuthority,
                    admin,
                    origin,
                    lease);
        }

        @Override
        public SecurityContext withMode(AdminAccessMode mode) {
            return new ExternalContext(
                    subject(),
                    connectionInfo(),
                    database(),
                    snapshot,
                    credential,
                    home,
                    this.mode,
                    procedureAuthority,
                    mode,
                    origin,
                    lease);
        }
    }
}
