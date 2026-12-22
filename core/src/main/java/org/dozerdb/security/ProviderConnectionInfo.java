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

import org.neo4j.internal.kernel.api.connectioninfo.ClientConnectionInfo;

/** Carries verified facts through upstream ContextInfo, which otherwise retains names only. No global registry. */
final class ProviderConnectionInfo extends ClientConnectionInfo implements CredentialProvenance, PolicyProvenance {
    private final ClientConnectionInfo original;
    private final AuthenticatedIdentity identity;
    private final long revision;
    private final java.util.Set<String> effectiveRoles;

    ProviderConnectionInfo(
            ClientConnectionInfo original,
            AuthenticatedIdentity identity,
            long revision,
            java.util.Set<String> effectiveRoles) {
        this.original = original;
        this.identity = identity;
        this.revision = revision;
        this.effectiveRoles = java.util.Set.copyOf(effectiveRoles);
    }

    @Override
    public AuthenticatedIdentity authenticatedIdentity() {
        return identity;
    }

    @Override
    public String principalId() {
        return identity.principalId();
    }

    @Override
    public long policyRevision() {
        return revision;
    }

    java.util.Set<String> effectiveRoles() {
        return effectiveRoles;
    }

    @Override
    public String asConnectionDetails() {
        return original.asConnectionDetails();
    }

    @Override
    public String protocol() {
        return original.protocol();
    }

    @Override
    public String connectionId() {
        return original.connectionId();
    }

    @Override
    public String clientAddress() {
        return original.clientAddress();
    }

    @Override
    public String requestURI() {
        return original.requestURI();
    }

    @Override
    public java.util.Map<String, String> boltAgent() {
        return original.boltAgent();
    }
}
