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

import java.util.List;
import org.eclipse.jetty.server.internal.HttpConnection;
import org.neo4j.kernel.api.net.NetworkConnectionTracker;
import org.neo4j.kernel.api.net.TrackedNetworkConnection;

/**
 * The DBMS's connection tracker, which also makes every HTTP/1.1 connection of the HTTP and the HTTPS connector
 * compare header values exactly.
 *
 * <p>Jetty keeps, for each connection, the header fields it has already parsed and by default matches a later header
 * line against them without regard to letter case. A request whose {@code Authorization} header differed from an
 * earlier one on the connection only in case was therefore handed on with the earlier value: a variant of an
 * accepted credential was admitted, and a credential sent after its refused variant was refused. Neo4j's connector
 * factories leave that default, but they report every HTTP/1.1 connection to this tracker as the connection opens,
 * before it reads its first byte; the connection's header matching is switched to exact comparison at that point, so
 * no request is parsed without it. HTTP/2 connections carry header fields in another encoding and are not affected;
 * Bolt connections are passed on unchanged.
 */
public final class ExactHeaderConnections implements NetworkConnectionTracker {
    private final NetworkConnectionTracker tracker;

    public ExactHeaderConnections(NetworkConnectionTracker tracker) {
        this.tracker = tracker;
    }

    @Override
    public void add(TrackedNetworkConnection connection) {
        if (connection instanceof HttpConnection http) {
            http.getParser().setHeaderCacheCaseSensitive(true);
        }
        tracker.add(connection);
    }

    @Override
    public String newConnectionId(String connector) {
        return tracker.newConnectionId(connector);
    }

    @Override
    public void remove(TrackedNetworkConnection connection) {
        tracker.remove(connection);
    }

    @Override
    public TrackedNetworkConnection get(String id) {
        return tracker.get(id);
    }

    @Override
    public List<TrackedNetworkConnection> activeConnections() {
        return tracker.activeConnections();
    }
}
