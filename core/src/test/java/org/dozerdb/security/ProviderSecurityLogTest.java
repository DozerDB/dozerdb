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

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.neo4j.exceptions.InvalidArgumentException;
import org.neo4j.graphdb.security.AuthorizationViolationException;
import org.neo4j.internal.kernel.api.connectioninfo.ClientConnectionInfo;
import org.neo4j.internal.kernel.api.security.AccessMode;
import org.neo4j.internal.kernel.api.security.AuthSubject;
import org.neo4j.internal.kernel.api.security.AuthenticationResult;
import org.neo4j.internal.kernel.api.security.SecurityContext;
import org.neo4j.logging.NullLog;

/**
 * On 5.26 Bolt writes nothing to the security log for a refused login, so {@link ProviderSecurityLog} keeps no mark
 * and drops no call: every context-free {@code error} is a denial, the same text twice included. A refused
 * ALTER CURRENT USER SET PASSWORD, which 5.26 does not log, is recorded through
 * {@link ProviderSecurityLog#ownPasswordRefused}. Events are written out by stopping the queue.
 */
class ProviderSecurityLogTest {
    private static final String WRONG = "failed to alter their own password: Invalid principal or credentials.";

    private final List<Map<String, Object>> written = new CopyOnWriteArrayList<>();
    private ProviderEvents events;
    private ProviderSecurityLog log;

    @BeforeEach
    void setUp() {
        events = new ProviderEvents(written::add, "server", true, 64);
        log = new ProviderSecurityLog(NullLog.getInstance());
        log.events(events);
    }

    /** The events recorded so far, written out: nothing is recorded after this. */
    private List<Map<String, Object>> events() throws Exception {
        events.stop();
        return written;
    }

    /** A context of {@code user}, natively authenticated or not; the user "unreadable" cannot be read. */
    private static SecurityContext context(String user, boolean nativelyAuthenticated) {
        var subject = new AuthSubject() {
            @Override
            public AuthenticationResult getAuthenticationResult() {
                return AuthenticationResult.SUCCESS;
            }

            @Override
            public boolean hasUsername(String username) {
                return user.equals(username);
            }

            @Override
            public String executingUser() {
                if (user.equals("unreadable")) throw new IllegalStateException("user cannot be read");
                return user;
            }

            @Override
            public boolean nativelyAuthenticated() {
                return nativelyAuthenticated;
            }
        };
        return new SecurityContext(subject, AccessMode.Static.FULL, ClientConnectionInfo.EMBEDDED_CONNECTION, "system");
    }

    @Test
    void everyContextFreeErrorIsADenial() {
        String unauthorized = "The client is unauthorized due to authentication failure.";
        log.error(unauthorized);
        log.error(unauthorized);
        log.error("User 'neo4j' " + WRONG);
        assertEquals(3, events.health().observed);
    }

    @Test
    void aWrongCurrentPasswordIsTheUsersInvalidCredentials() throws Exception {
        log.ownPasswordRefused(context("alice", true), new InvalidArgumentException("User 'alice' " + WRONG));
        var recorded = events();
        assertEquals(1, recorded.size(), recorded.toString());
        assertEquals("AUTHORIZATION_DENIED", recorded.get(0).get("action"));
        assertEquals("INVALID_CREDENTIALS", recorded.get(0).get("reason"));
        assertEquals("alice", recorded.get(0).get("executingUser"));
    }

    @Test
    void aUserNameHoldingTheWrongPasswordWordsDoesNotMakeAnotherRefusalAWrongPassword() throws Exception {
        // An administrator may give a user any name; this one holds Neo4j's wording of a wrong password.
        String name = "x' " + WRONG;
        log.ownPasswordRefused(
                context(name, true),
                new InvalidArgumentException("User '" + name
                        + "' failed to alter their own password: Old password and new password cannot be the same."));
        assertEquals(List.of(), events());
    }

    @Test
    void aUserNotNativelyAuthenticatedRefusedTheChangeIsRecorded() throws Exception {
        log.ownPasswordRefused(
                context("oidc-user", false),
                new AuthorizationViolationException("`ALTER CURRENT USER` is not permitted."));
        var recorded = events();
        assertEquals(1, recorded.size(), recorded.toString());
        assertEquals("NOT_NATIVELY_AUTHENTICATED", recorded.get(0).get("reason"));
        assertEquals("oidc-user", recorded.get(0).get("executingUser"));
    }

    @Test
    void aNativeUsersAuthorizationRefusalIsNotRecordedAgain() throws Exception {
        // A natively authenticated user is never refused for that reason; such a refusal is a privilege check,
        // which records its own denial.
        log.ownPasswordRefused(
                context("alice", true), new AuthorizationViolationException("`ALTER CURRENT USER` is not permitted."));
        assertEquals(List.of(), events());
    }

    @Test
    void aFailureRecordingTheRefusalIsAddedToItAndNeverThrown() throws Exception {
        var refusal = new InvalidArgumentException("User 'unreadable' " + WRONG);
        log.ownPasswordRefused(context("unreadable", true), refusal);
        assertEquals(1, refusal.getSuppressed().length);
        assertEquals("user cannot be read", refusal.getSuppressed()[0].getMessage());
    }
}
