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

import java.util.Map;
import org.neo4j.internal.kernel.api.connectioninfo.ClientConnectionInfo;
import org.neo4j.internal.kernel.api.security.LoginContext;
import org.neo4j.kernel.api.security.AuthManager;
import org.neo4j.kernel.api.security.AuthToken;
import org.neo4j.kernel.api.security.exception.InvalidAuthTokenException;

/**
 * The authentication manager of the separate server-side routing listener (`dbms.routing.enabled`), which carries
 * cluster-routed work. A standalone DozerDB has no peer to accept it from, so every client authentication there is
 * refused explicitly, whichever providers are configured: never delegated to a provider and never answered by a
 * failure inside the server.
 */
final class RoutingConnectorRefusal extends AuthManager {
    private final ProviderEvents events;

    /** @param events where each refused attempt is recorded for the security log */
    RoutingConnectorRefusal(ProviderEvents events) {
        this.events = events;
    }

    @Override
    public LoginContext login(Map<String, Object> authToken, ClientConnectionInfo connectionInfo)
            throws InvalidAuthTokenException {
        AuthToken.clearCredentials(authToken);
        events.record(
                ProviderEvents.Action.AUTHENTICATION_FAILURE,
                ProviderEvents.Reason.ROUTING_CONNECTOR,
                "routing",
                null,
                org.neo4j.internal.kernel.api.security.AbstractSecurityLog.ContextInfo.from(connectionInfo),
                null);
        throw InvalidAuthTokenException.unsupportedAuthenticationToken(
                ": the routing connector accepts no client authentication; connect to the Bolt connector");
    }

    @Override
    public LoginContext impersonate(LoginContext originalAuth, String userToImpersonate) {
        throw new UnsupportedOperationException("The routing connector accepts no client authentication");
    }
}
