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

import java.util.UUID;
import java.util.function.LongSupplier;
import org.neo4j.internal.kernel.api.security.SecurityContext;

/** Provider-neutral propagation of an originating, non-extending authorization lifetime. */
public interface LeasedSecurityContext {
    AuthorizationLease lease();

    /**
     * The admission this context descends from; null until a transaction has been admitted. Its deadline is the
     * bound of the originating transaction's own timeout, which no transaction derived from it outlasts.
     */
    AuthorizationLease.Origin origin();

    SecurityContext forTransaction(
            UUID databaseId, long sequence, Runnable cancellation, long deadlineNanos, LongSupplier clock);
}
