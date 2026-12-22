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

/** Immutable authority metadata of this context's snapshot, never a current-policy lookup. */
public interface PolicyProvenance {
    String principalId();

    long policyRevision();
}
