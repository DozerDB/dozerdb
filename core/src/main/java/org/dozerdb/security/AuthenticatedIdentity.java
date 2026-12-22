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

import java.time.Instant;

/**
 * Verified immutable provenance. Display/lookup names never replace the provider-qualified principal.
 *
 * @param keyId the key ID of the provider key that signed this credential
 * @param keyThumbprint the RFC 7638 thumbprint of that key's material; trust is bound to the material, so material
 *     the provider replaced under the same key ID no longer authorizes this credential
 * @param credentialId opaque marker of this one credential instance (one token); never logged or sent
 */
public record AuthenticatedIdentity(
        String provider,
        String issuer,
        String subject,
        String username,
        String principalId,
        Instant credentialExpiresAt,
        long credentialDeadlineNanos,
        String keyId,
        String keyThumbprint,
        String credentialId) {

    /**
     * Budget left on the credential in nanoseconds, never positive once either the monotonic deadline or the
     * wall-clock expiry has passed.
     */
    public long credentialRemainingNanos() {
        long remaining = credentialDeadlineNanos - System.nanoTime();
        return Instant.now().isBefore(credentialExpiresAt) ? remaining : Math.min(remaining, 0);
    }

    /**
     * The name an identity that is not linked to a local user acts and is shown under: its provider and its
     * username claim, separated by a colon. Neither local user names nor provider names can contain a colon, so it
     * never equals a local user's name or another provider's identity, and every name-based self check (own
     * transactions, own connections, own privileges, home database) stays with this identity.
     */
    public String qualifiedName() {
        return provider + ":" + username;
    }

    public boolean credentialExpired() {
        return credentialRemainingNanos() <= 0;
    }
}
