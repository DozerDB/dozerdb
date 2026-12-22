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

import java.util.Map;
import java.util.Set;
import org.neo4j.internal.kernel.api.connectioninfo.ClientConnectionInfo;
import org.neo4j.internal.kernel.api.security.AbstractSecurityLog;
import org.neo4j.internal.kernel.api.security.AccessMode;
import org.neo4j.internal.kernel.api.security.AdminAccessMode;
import org.neo4j.internal.kernel.api.security.AdminActionOnResource;
import org.neo4j.internal.kernel.api.security.AuthenticationResult;
import org.neo4j.internal.kernel.api.security.DatabaseAccessMode;
import org.neo4j.internal.kernel.api.security.LoginContext;
import org.neo4j.internal.kernel.api.security.PermissionState;
import org.neo4j.internal.kernel.api.security.SecurityContext;
import org.neo4j.kernel.api.security.AuthManager;
import org.neo4j.kernel.api.security.AuthToken;
import org.neo4j.kernel.api.security.exception.InvalidAuthTokenException;
import org.neo4j.kernel.api.security.provider.SecurityProvider;
import org.neo4j.kernel.database.PrivilegeDatabaseReference;

/** Authentication delegates to Community's credential and throttling implementation; authorization does not. */
public final class NativeSecurityProvider implements SecurityProvider {
    private final AuthManager manager;
    private final AuthManager routing;
    private final UnmatchedCredential unmatched = new UnmatchedCredential();

    public NativeSecurityProvider(
            SecurityProvider nativeCredentials, NativePolicy policy, String homeDatabase, ProviderEvents events) {
        routing = new RoutingConnectorRefusal(events);
        manager = new AuthManager() {
            @Override
            public LoginContext impersonate(LoginContext original, String user) {
                return nativeCredentials.authManager().impersonate(original, user);
            }

            @Override
            public LoginContext login(Map<String, Object> token, ClientConnectionInfo connection)
                    throws InvalidAuthTokenException {
                String attempted = token.get("principal") instanceof String name ? name : null;
                try {
                    var known = attempted == null ? null : policy.beforeAuthentication(attempted);
                    var before = known == null ? null : known.identity();
                    // Community hashes the password only of a user that has a native one: a name that is no
                    // user, and a user without a native password, are refused without that work, so the time a
                    // refusal takes would tell them apart. For those the password is checked here against a
                    // credential nobody has, at the same cost, and the answer is not used. It is done first,
                    // because Community's login clears the password, and apart from its count of failed
                    // attempts, which is kept per name for good and so only for names that are users.
                    if (known != null && !known.nativePassword()) unmatched.spend(token);
                    var authenticated = nativeCredentials.authManager().login(token, connection);
                    var result = authenticated.subject().getAuthenticationResult();
                    boolean accepted = result == AuthenticationResult.SUCCESS
                            || result == AuthenticationResult.PASSWORD_CHANGE_REQUIRED;
                    // While a policy change is committing only a user the server remembers can log in. Every
                    // other login then ends the same way, whatever the name and the password: an answer that
                    // told a wrong password apart would tell which names the server remembers, and so exist.
                    if (known != null && known.pending() && !(accepted && before != null))
                        throw org.neo4j.graphdb.TransientTransactionFailureException.outdatedRead();
                    if (!accepted) {
                        events.authentication(
                                ProviderEvents.Action.AUTHENTICATION_FAILURE,
                                ProviderEvents.Reason.INVALID_CREDENTIALS,
                                attempted,
                                null,
                                connection);
                        return new org.neo4j.server.security.auth.BasicLoginContext(null, result, connection);
                    }
                    var bound = policy.identity(authenticated.subject().executingUser());
                    if (!sameLogin(before, bound)) {
                        if (known != null && known.pending())
                            throw org.neo4j.graphdb.TransientTransactionFailureException.outdatedRead();
                        events.authentication(
                                ProviderEvents.Action.AUTHENTICATION_FAILURE,
                                ProviderEvents.Reason.IDENTITY_CHANGED,
                                attempted,
                                null,
                                connection);
                        return new org.neo4j.server.security.auth.BasicLoginContext(
                                null, AuthenticationResult.FAILURE, connection);
                    }
                    events.authentication(
                            ProviderEvents.Action.AUTHENTICATION_SUCCESS,
                            result == AuthenticationResult.PASSWORD_CHANGE_REQUIRED
                                    ? ProviderEvents.Reason.PASSWORD_CHANGE_REQUIRED
                                    : ProviderEvents.Reason.AUTHENTICATED,
                            attempted,
                            bound,
                            connection);
                    return new LoginContext(authenticated.subject(), connection) {
                        @Override
                        public SecurityContext authorize(
                                IdLookup lookup,
                                PrivilegeDatabaseReference database,
                                AbstractSecurityLog log,
                                long evaluationTime) {
                            try {
                                var original = authenticated.authorize(lookup, database, log, evaluationTime);
                                var authority =
                                        policy.authorization(bound, subject().executingUser());
                                var identity = authority.identity();
                                if (!sameLogin(bound, identity))
                                    throw org.neo4j.graphdb.security.AuthorizationViolationException
                                            .permissionDeniedUnauthorized();
                                var effectiveHome = identity.home() == null ? homeDatabase : identity.home();
                                var snapshot = authority.snapshot();
                                if (!canAccess(snapshot, effectiveHome, database.name()))
                                    throw org.neo4j.graphdb.security.AuthorizationViolationException
                                            .permissionDeniedForbidden();
                                AccessMode mode = original.mode();
                                if (subject().getAuthenticationResult() == AuthenticationResult.SUCCESS)
                                    mode = new NativeAccessMode(snapshot, lookup, database.name(), effectiveHome);
                                return new Context(
                                        original, mode, snapshot, null, effectiveHome, policy, bound, null, null, mode);
                            } catch (org.neo4j.graphdb.security.AuthorizationViolationException denied) {
                                events.record(
                                        ProviderEvents.Action.AUTHORIZATION_DENIED,
                                        ProviderEvents.Reason.ACCESS_DENIED,
                                        "native",
                                        null,
                                        AbstractSecurityLog.ContextInfo.from(this, database.name()),
                                        ProviderEvents.principal(bound));
                                throw denied;
                            }
                        }
                    };
                } catch (InvalidAuthTokenException failure) {
                    events.authentication(
                            ProviderEvents.Action.AUTHENTICATION_FAILURE,
                            ProviderEvents.Reason.INVALID_TOKEN,
                            attempted,
                            null,
                            connection);
                    throw InvalidAuthTokenException.unsupportedAuthenticationToken(": invalid authentication fields");
                } catch (RuntimeException failure) {
                    events.authentication(
                            ProviderEvents.Action.TRUST_FAILURE,
                            ProviderEvents.Reason.PROVIDER_UNAVAILABLE,
                            attempted,
                            null,
                            connection);
                    throw org.neo4j.graphdb.security.AuthProviderFailedException.internalError(
                            "Authentication provider unavailable",
                            "Authentication could not be completed; inspect security evidence.");
                } finally {
                    AuthToken.clearCredentials(token);
                }
            }
        };
    }

    @Override
    public AuthManager authManager() {
        return manager;
    }

    @Override
    public AuthManager inClusterAuthManager() {
        return routing;
    }

    @Override
    public AuthManager domainSocketAuthManager() {
        return manager;
    }

    private static boolean sameLogin(NativePolicy.Identity expected, NativePolicy.Identity current) {
        return expected != null
                && current != null
                && !current.suspended()
                && expected.principalId().equals(current.principalId())
                && expected.name().equals(current.name())
                && expected.credentialVersion().equals(current.credentialVersion());
    }

    private static boolean canAccess(NativePolicy.Snapshot snapshot, String home, String database) {
        return database.equals("system")
                || snapshot.permission(org.neo4j.internal.kernel.api.security.PrivilegeAction.ACCESS, database, home)
                        == PermissionState.EXPLICIT_GRANT;
    }

    public static final class Context extends SecurityContext implements LeasedSecurityContext, PolicyProvenance {
        private final NativePolicy.Snapshot snapshot;
        private final AdminAccessMode adminMode;
        private final AccessMode procedureAuthority;
        private final String homeDatabase;
        private final NativePolicy policy;
        private final NativePolicy.Identity identity;
        private final AuthorizationLease.Origin origin;
        private final AuthorizationLease lease;

        private Context(
                SecurityContext original,
                AccessMode mode,
                NativePolicy.Snapshot snapshot,
                AdminAccessMode adminMode,
                String homeDatabase,
                NativePolicy policy,
                NativePolicy.Identity identity,
                AuthorizationLease.Origin origin,
                AuthorizationLease lease,
                AccessMode procedureAuthority) {
            super(original.subject(), mode, original.connectionInfo(), original.database());
            this.snapshot = snapshot;
            this.procedureAuthority = procedureAuthority;
            this.adminMode = adminMode;
            this.homeDatabase = homeDatabase;
            this.policy = policy;
            this.identity = identity;
            this.origin = origin;
            this.lease = lease;
        }

        @Override
        public SecurityContext authorize(
                IdLookup lookup, PrivilegeDatabaseReference database, AbstractSecurityLog log, long evaluationTime) {
            if (lease != null) lease.assertDerivationAllowed();
            var current =
                    policy.authorization(identity, subject().executingUser()).identity();
            // A lease has just made this check from the same dependencies, and remembers how far it got.
            if (!sameLogin(identity, current)
                    || (lease == null && policy.changedSince(snapshot.revision(), snapshot.dependencies())))
                throw org.neo4j.graphdb.security.AuthorizationViolationException.permissionDeniedUnauthorized();
            if (!canAccess(snapshot, homeDatabase, database.name()))
                throw org.neo4j.graphdb.security.AuthorizationViolationException.permissionDeniedForbidden();
            AccessMode authority = subject().getAuthenticationResult() == AuthenticationResult.SUCCESS
                    ? new NativeAccessMode(snapshot, lookup, database.name(), homeDatabase)
                    : procedureAuthority;
            AccessMode rebound = org.neo4j.kernel.impl.api.security.AuthorizationModeRebinder.rebind(
                    mode, procedureAuthority, authority);
            if (mode != procedureAuthority) rebound = new NativeProcedureAccessMode(rebound, authority);
            var target = new SecurityContext(subject(), rebound, connectionInfo(), database.name());
            return new Context(
                    target, rebound, snapshot, adminMode, homeDatabase, policy, identity, origin, lease, authority);
        }

        public Context forTransaction(
                java.util.UUID databaseId,
                long sequence,
                Runnable cancellation,
                long deadlineNanos,
                java.util.function.LongSupplier clock) {
            if (lease != null) deadlineNanos = Math.min(deadlineNanos, lease.deadlineNanos());
            if (origin != null) deadlineNanos = Math.min(deadlineNanos, origin.deadlineNanos());
            var admittedOrigin = origin == null
                    ? new AuthorizationLease.Origin(
                            java.util.UUID.randomUUID(),
                            principalId(),
                            subject().authenticatedUser(),
                            subject().executingUser(),
                            identity.credentialVersion(),
                            policyRevision(),
                            snapshot.dependencies(),
                            databaseId,
                            deadlineNanos)
                    : origin;
            var admitted = new AuthorizationLease(
                            policy, admittedOrigin, databaseId, sequence, cancellation, deadlineNanos, clock)
                    .continuingFrom(lease);
            return new Context(
                    this,
                    mode,
                    snapshot,
                    adminMode,
                    homeDatabase,
                    policy,
                    identity,
                    admittedOrigin,
                    admitted,
                    procedureAuthority);
        }

        public AuthorizationLease lease() {
            return lease;
        }

        /** The admission this context descends from; null until a transaction has been admitted. */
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

        public String principalId() {
            return snapshot.principalId();
        }

        public long policyRevision() {
            return snapshot.revision();
        }

        @Override
        public DatabaseAccessMode databaseAccessMode() {
            return new DatabaseAccessMode() {
                @Override
                public boolean canSeeDatabase(org.neo4j.kernel.database.DatabaseReference database) {
                    return canAccessDatabase(database);
                }

                @Override
                public boolean canAccessDatabase(org.neo4j.kernel.database.DatabaseReference database) {
                    return canAccess(snapshot, homeDatabase, database.name());
                }
            };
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
            // ProcedureCaller supplies the invocation's administrative mode after checking
            // execute and boost. It also preserves the upstream secrets-management exception.
            return adminMode == null ? snapshot.adminPermission(action, homeDatabase) : adminMode.allows(action);
        }

        @Override
        public SecurityContext withMode(AccessMode mode) {
            var derived = mode instanceof org.neo4j.kernel.impl.api.security.RestrictedAccessMode
                            || mode instanceof org.neo4j.kernel.impl.api.security.OverriddenAccessMode
                    ? new NativeProcedureAccessMode(mode, procedureAuthority)
                    : mode;
            return new Context(
                    this,
                    derived,
                    snapshot,
                    adminMode,
                    homeDatabase,
                    policy,
                    identity,
                    origin,
                    lease,
                    procedureAuthority);
        }

        @Override
        public SecurityContext withMode(AdminAccessMode mode) {
            return new Context(
                    this, this.mode, snapshot, mode, homeDatabase, policy, identity, origin, lease, procedureAuthority);
        }
    }
}
