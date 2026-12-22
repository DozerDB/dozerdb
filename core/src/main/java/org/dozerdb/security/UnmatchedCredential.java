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

import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Map;
import org.neo4j.kernel.api.security.AuthToken;
import org.neo4j.kernel.impl.security.Credential;
import org.neo4j.server.security.SecureHasher;
import org.neo4j.server.security.SystemGraphCredential;

/**
 * A stored credential of no user, made when the server starts from a random password that is then discarded, with
 * the hash Neo4j gives a password set now. A login whose name has no native password checks the password it was
 * sent against this one, so that it costs the hashing work of a login whose name has one. Nothing ever matches it,
 * and what the check answers is not used.
 */
final class UnmatchedCredential {
    private final Credential credential;

    UnmatchedCredential() {
        byte[] password = new byte[32];
        new SecureRandom().nextBytes(password);
        credential = SystemGraphCredential.createCredentialForPassword(password, new SecureHasher());
        // The hasher makes what it compares with on its first check, and not safely for two threads at once; this
        // check makes it here, before any login can ask.
        credential.matchesPassword(password);
        Arrays.fill(password, (byte) 0);
    }

    /**
     * Checks the password of a token that the native credential check would take as far as its user: one of the
     * basic scheme, with a name and a password. Any other token is refused there before a user is read, whatever
     * its name, and costs nothing here either.
     */
    void spend(Map<String, Object> token) {
        if (AuthToken.BASIC_SCHEME.equals(token.get(AuthToken.SCHEME_KEY))
                && token.get(AuthToken.PRINCIPAL) instanceof String
                && token.get(AuthToken.CREDENTIALS) instanceof byte[] password) credential.matchesPassword(password);
    }
}
