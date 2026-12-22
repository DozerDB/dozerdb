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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Map;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.neo4j.bolt.security.error.AuthenticationException;
import org.neo4j.gqlstatus.GqlStatus;
import org.neo4j.gqlstatus.GqlStatusInfoCodes;
import org.neo4j.internal.kernel.api.connectioninfo.ClientConnectionInfo;
import org.neo4j.internal.kernel.api.security.AuthSubject;
import org.neo4j.internal.kernel.api.security.AuthenticationResult;
import org.neo4j.internal.kernel.api.security.LoginContext;
import org.neo4j.internal.kernel.api.security.SecurityContext;
import org.neo4j.internal.kernel.api.security.StaticAccessMode;
import org.neo4j.kernel.api.security.AuthManager;
import org.neo4j.kernel.api.security.exception.InvalidAuthTokenException;
import org.neo4j.logging.NullLog;
import org.neo4j.server.security.auth.BasicLoginContext;

/**
 * The mark {@link ProviderSecurityLog#boltLogins} sets for a refused Bolt login, and the one context-free
 * {@code error} it lets pass unrecorded: the report Bolt writes of that refusal, with Bolt's own text and status.
 * Any other context-free {@code error} is a denial, marked thread or not, and a call that does not match clears the
 * mark. The events are counted by {@code observed}; nothing delivers them.
 */
class ProviderSecurityLogTest {
    /** The status every Bolt report of a refused login carries ({@code SecurityExceptionLogger}). */
    private static final GqlStatus REPORTED = GqlStatusInfoCodes.STATUS_42NFF.getGqlStatus();

    private static final String UNAUTHORIZED =
            AuthenticationException.unauthorized().legacyMessage();
    private static final String RATE_LIMITED =
            AuthenticationException.rateLimit().legacyMessage();
    /** A real context-free refusal of Neo4j's: a wrong current password in ALTER CURRENT USER. */
    private static final String OWN_PASSWORD =
            "User 'neo4j' failed to alter their own password: Invalid principal or credentials.";

    private final java.util.List<Map<String, Object>> written = new java.util.concurrent.CopyOnWriteArrayList<>();
    private ProviderEvents events;
    private ProviderSecurityLog log;
    private Login next;
    private AuthManager bolt;

    @FunctionalInterface
    private interface Login {
        LoginContext login() throws InvalidAuthTokenException;
    }

    @BeforeEach
    void setUp() {
        events = new ProviderEvents(written::add, "server", true, 64);
        log = new ProviderSecurityLog(NullLog.getInstance());
        log.events(events);
        bolt = log.boltLogins(new AuthManager() {
            @Override
            public LoginContext login(Map<String, Object> token, ClientConnectionInfo connection)
                    throws InvalidAuthTokenException {
                return next.login();
            }

            @Override
            public LoginContext impersonate(LoginContext original, String user) {
                throw new UnsupportedOperationException();
            }
        });
    }

    private long recorded() {
        return events.health().observed;
    }

    private void loginEnding(AuthenticationResult result) throws Exception {
        next = () -> new BasicLoginContext(null, result, ClientConnectionInfo.EMBEDDED_CONNECTION);
        bolt.login(Map.of(), ClientConnectionInfo.EMBEDDED_CONNECTION);
    }

    @Test
    void boltsReportOfARefusedLoginIsNotRecordedAgainButTheNextContextFreeErrorIs() throws Exception {
        loginEnding(AuthenticationResult.FAILURE);
        log.error(UNAUTHORIZED, REPORTED);
        assertEquals(0, recorded());
        log.error(UNAUTHORIZED, REPORTED);
        assertEquals(1, recorded(), "The mark covers one report only");
    }

    @Test
    void aRateLimitedLoginIsReportedWithTheRateLimitText() throws Exception {
        loginEnding(AuthenticationResult.TOO_MANY_ATTEMPTS);
        log.error(RATE_LIMITED, REPORTED);
        assertEquals(0, recorded());

        loginEnding(AuthenticationResult.TOO_MANY_ATTEMPTS);
        log.error(UNAUTHORIZED, REPORTED);
        assertEquals(1, recorded(), "Not the text Bolt reports for this refusal");
    }

    @Test
    void anInvalidTokenIsReportedWithItsOwnText() throws Exception {
        var invalid = InvalidAuthTokenException.unsupportedAuthenticationToken(": the reason");
        next = () -> {
            throw invalid;
        };
        assertThrows(
                InvalidAuthTokenException.class, () -> bolt.login(Map.of(), ClientConnectionInfo.EMBEDDED_CONNECTION));
        log.error(invalid.legacyMessage(), REPORTED);
        assertEquals(0, recorded());
    }

    @Test
    void aStaleMarkNeverSwallowsADenialWithAnotherTextAndIsClearedByIt() throws Exception {
        loginEnding(AuthenticationResult.FAILURE);
        log.error(OWN_PASSWORD, REPORTED);
        assertEquals(1, recorded(), "A denial with another text is recorded while the thread is marked");
        log.error(UNAUTHORIZED, REPORTED);
        assertEquals(2, recorded(), "That denial cleared the mark");
    }

    @Test
    void theReportTextWithAnotherStatusIsRecorded() throws Exception {
        loginEnding(AuthenticationResult.FAILURE);
        log.error(UNAUTHORIZED, GqlStatusInfoCodes.STATUS_42N51.getGqlStatus());
        assertEquals(1, recorded());
    }

    @Test
    void theOtherContextFreeErrorsAreAlwaysDenials() throws Exception {
        loginEnding(AuthenticationResult.FAILURE);
        log.error(UNAUTHORIZED);
        log.error("%s", UNAUTHORIZED);
        assertEquals(2, recorded());
    }

    @Test
    void anAdmittedLoginOrAFailureOfAnotherKindLeavesNoMark() throws Exception {
        for (var admitted :
                new AuthenticationResult[] {AuthenticationResult.SUCCESS, AuthenticationResult.PASSWORD_CHANGE_REQUIRED
                }) {
            loginEnding(admitted);
            log.error(UNAUTHORIZED, REPORTED);
        }
        assertEquals(2, recorded());

        next = () -> {
            throw new IllegalStateException("provider unavailable");
        };
        assertThrows(IllegalStateException.class, () -> bolt.login(Map.of(), ClientConnectionInfo.EMBEDDED_CONNECTION));
        log.error(UNAUTHORIZED, REPORTED);
        assertEquals(3, recorded());
    }

    @Test
    void aRefusedLoginFollowedByAnAdmittedOneOnTheSameThreadLeavesNoMark() throws Exception {
        loginEnding(AuthenticationResult.FAILURE);
        loginEnding(AuthenticationResult.SUCCESS);
        log.error(UNAUTHORIZED, REPORTED);
        assertEquals(1, recorded());
    }

    @Test
    void theMarkBelongsToTheThreadOfTheLogin() throws Exception {
        loginEnding(AuthenticationResult.FAILURE);
        var other = Executors.newSingleThreadExecutor();
        try {
            other.submit(() -> log.error(UNAUTHORIZED, REPORTED)).get();
        } finally {
            other.shutdownNow();
        }
        assertEquals(1, recorded());
        log.error(UNAUTHORIZED, REPORTED);
        assertEquals(1, recorded(), "The login's own thread still reports it once");
    }

    // The scope of an ALTER CURRENT USER SET PASSWORD (ProviderSecurityLog.ownPasswordChange).

    private static final String WRONG = "failed to alter their own password: Invalid principal or credentials.";

    /** A context of {@code user}, natively authenticated or not, on {@code database}; its user names may fail. */
    private static SecurityContext context(String user, boolean nativelyAuthenticated, String database) {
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
        return new SecurityContext(subject, StaticAccessMode.FULL, ClientConnectionInfo.EMBEDDED_CONNECTION, database);
    }

    /** The events recorded so far, written out: nothing is recorded after this. */
    private java.util.List<Map<String, Object>> events() throws Exception {
        events.stop();
        return written;
    }

    private void reported(SecurityContext context, String message) {
        log.ownPasswordChange(context, () -> {
            log.error(message, REPORTED);
            return null;
        });
    }

    @Test
    void aWrongCurrentPasswordInTheScopeIsTheUsersInvalidCredentials() throws Exception {
        reported(context("alice", true, "system"), "User 'alice' " + WRONG);
        var recorded = events();
        assertEquals(1, recorded.size(), recorded.toString());
        assertEquals("AUTHORIZATION_DENIED", recorded.get(0).get("action"));
        assertEquals("INVALID_CREDENTIALS", recorded.get(0).get("reason"));
        assertEquals("alice", recorded.get(0).get("executingUser"));
    }

    @Test
    void anotherRefusalInTheScopeIsTheUsersAccessDenial() throws Exception {
        reported(
                context("alice", true, "system"),
                "User 'alice' failed to alter their own password: Old password and new password cannot be the same.");
        var recorded = events();
        assertEquals(1, recorded.size(), recorded.toString());
        assertEquals("ACCESS_DENIED", recorded.get(0).get("reason"));
        assertEquals("alice", recorded.get(0).get("executingUser"));
    }

    @Test
    void aUserNameHoldingTheWrongPasswordWordsDoesNotMakeAnotherRefusalAWrongPassword() throws Exception {
        // An administrator may give a user any name; this one holds Neo4j's wording of a wrong password.
        String name = "x' " + WRONG;
        reported(
                context(name, true, "system"),
                "User '" + name
                        + "' failed to alter their own password: Old password and new password cannot be the same.");
        var recorded = events();
        assertEquals(1, recorded.size(), recorded.toString());
        assertEquals("ACCESS_DENIED", recorded.get(0).get("reason"));
    }

    @Test
    void theScopeEndsWhenTheChangeFails() throws Exception {
        var failure = new IllegalStateException("the change failed");
        assertSame(
                failure,
                assertThrows(
                        IllegalStateException.class,
                        () -> log.ownPasswordChange(context("alice", true, "system"), () -> {
                            throw failure;
                        })));
        log.error("User 'alice' " + WRONG, REPORTED);
        var recorded = events();
        assertEquals(1, recorded.size(), recorded.toString());
        assertEquals("ACCESS_DENIED", recorded.get(0).get("reason"), "Context-free again after the scope");
        assertEquals("unknown", recorded.get(0).get("executingUser"));
    }

    @Test
    void anInnerScopeRestoresTheOuterOne() throws Exception {
        log.ownPasswordChange(context("alice", true, "outer"), () -> {
            reported(context("bob", true, "inner"), "User 'bob' " + WRONG);
            log.error("User 'alice' " + WRONG, REPORTED);
            return null;
        });
        var recorded = events();
        assertEquals(2, recorded.size(), recorded.toString());
        assertEquals("inner", recorded.get(0).get("database"));
        assertEquals("outer", recorded.get(1).get("database"));
        assertEquals("alice", recorded.get(1).get("executingUser"));
    }

    @Test
    void aUserNotNativelyAuthenticatedRefusedTheChangeIsRecordedOnce() throws Exception {
        var refusal = org.neo4j.graphdb.security.AuthorizationViolationException.alterCurrentUserNotAllowed();
        assertSame(
                refusal,
                assertThrows(
                        RuntimeException.class,
                        () -> log.ownPasswordChange(context("oidc-user", false, "system"), () -> {
                            throw refusal;
                        })));
        var recorded = events();
        assertEquals(1, recorded.size(), recorded.toString());
        assertEquals("AUTHORIZATION_DENIED", recorded.get(0).get("action"));
        assertEquals("NOT_NATIVELY_AUTHENTICATED", recorded.get(0).get("reason"));
        assertEquals("oidc-user", recorded.get(0).get("executingUser"));
    }

    @Test
    void aNativeUsersAuthorizationRefusalIsNotRecordedAgain() throws Exception {
        // A natively authenticated user is never refused for that reason; such a refusal is a privilege check,
        // which records its own denial.
        var refusal = org.neo4j.graphdb.security.AuthorizationViolationException.alterCurrentUserNotAllowed();
        assertThrows(
                RuntimeException.class,
                () -> log.ownPasswordChange(context("alice", true, "system"), () -> {
                    throw refusal;
                }));
        assertEquals(0, events().size());
    }

    @Test
    void aFailureRecordingTheRefusalNeverReplacesIt() throws Exception {
        var refusal = org.neo4j.graphdb.security.AuthorizationViolationException.alterCurrentUserNotAllowed();
        var thrown = assertThrows(
                RuntimeException.class,
                () -> log.ownPasswordChange(context("unreadable", false, "system"), () -> {
                    throw refusal;
                }));
        assertSame(refusal, thrown);
        assertEquals(1, refusal.getSuppressed().length, java.util.Arrays.toString(refusal.getSuppressed()));
    }
}
