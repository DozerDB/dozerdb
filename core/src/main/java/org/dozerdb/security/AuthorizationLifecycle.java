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

/** Trusted host instrumentation; callbacks never run under the authorization coordinator. */
@FunctionalInterface
public interface AuthorizationLifecycle {
    AuthorizationLifecycle NONE = lease -> {};

    void initialized(AuthorizationLease lease);

    default void nativePolicyRead(String name) {}

    /** A cold authorization read has released its store locks, before its result is validated. */
    default void nativeAuthorityLoaded(String name) {}

    default void initializing(AuthorizationLease lease) {}

    default void beforeCommitPermission(AuthorizationLease lease) {}

    default void commitPermitted(AuthorizationLease lease) {}

    default void beforeOutputPermission(AuthorizationLease lease) {}

    default void outputPermitted(AuthorizationLease lease) {}

    default void beforeTokenPermission(AuthorizationLease lease) {}

    default void tokenPermitted(AuthorizationLease lease) {}

    /**
     * The host may be about to be told to terminate the transaction of {@code lease} for a policy change. The
     * lease has ended, for that change or for an earlier cause; the transaction does not carry the host's mark
     * yet. The lease decides afterwards and may still decline the signal: when it is retired, when it now belongs
     * to another transaction sequence or borrower, when a commit permit is held, or when a protected effect is in
     * progress.
     */
    default void beforePolicyTerminationSignal(AuthorizationLease lease) {}
}
