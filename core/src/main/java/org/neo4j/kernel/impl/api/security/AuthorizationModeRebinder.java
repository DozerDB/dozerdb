/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.neo4j.kernel.impl.api.security;

import org.neo4j.internal.kernel.api.security.AccessMode;

/** Recreates the supported immutable scope transformations with a newly resolved database authority. */
public final class AuthorizationModeRebinder {
    private AuthorizationModeRebinder() {}

    public static AccessMode rebind(AccessMode mode, AccessMode authority, AccessMode replacement) {
        if (mode == authority) return replacement;
        if (mode instanceof OverriddenAccessMode wrapped)
            return new OverriddenAccessMode(rebind(wrapped.original, authority, replacement), wrapped.wrapping);
        if (mode instanceof RestrictedAccessMode wrapped)
            return new RestrictedAccessMode(rebind(wrapped.original, authority, replacement), wrapped.wrapping);
        return mode;
    }
}
