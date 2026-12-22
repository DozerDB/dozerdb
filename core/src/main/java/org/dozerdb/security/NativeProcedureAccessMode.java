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

import org.neo4j.internal.kernel.api.security.AccessMode;
import org.neo4j.internal.kernel.api.security.PermissionState;
import org.neo4j.internal.kernel.api.security.StaticAccessMode;
import org.neo4j.kernel.impl.api.security.RestrictedAccessMode;

/** Retains the kernel's derived rights while resolving aggregation boost in its own ID namespace. */
final class NativeProcedureAccessMode extends RestrictedAccessMode {
    private final AccessMode authority;

    NativeProcedureAccessMode(AccessMode derived, AccessMode authority) {
        // FULL adds no restriction: all graph/write decisions remain those of the derived mode.
        super(derived, StaticAccessMode.FULL);
        this.authority = authority;
    }

    @Override
    public PermissionState shouldBoostAggregatingFunction(int id) {
        // At the calendar pin WrappedAccessMode dispatches this to shouldBoostFunction.
        // Scalar and aggregation IDs are independent, so use the original native lookup.
        return authority.shouldBoostAggregatingFunction(id);
    }
}
