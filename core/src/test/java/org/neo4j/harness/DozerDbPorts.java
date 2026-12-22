/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.neo4j.harness;

import org.neo4j.configuration.connectors.ConnectorPortRegister;
import org.neo4j.configuration.connectors.ConnectorType;
import org.neo4j.internal.helpers.HostnamePort;
import org.neo4j.kernel.internal.GraphDatabaseAPI;

/** Ports of an in-process server's listeners that {@link Neo4j} does not expose as a URI. */
public final class DozerDbPorts {

    /** The bound port of the separate server-side routing listener ({@code server.routing.listen_address}). */
    public static int routingPort(Neo4j server) {
        return routingAddress(server).getPort();
    }

    /** The bound address of the separate server-side routing listener, or {@code null} when it is not open. */
    public static HostnamePort routingAddress(Neo4j server) {
        return ((GraphDatabaseAPI) server.defaultDatabaseService())
                .getDependencyResolver()
                .resolveDependency(ConnectorPortRegister.class)
                .getLocalAddress(ConnectorType.INTRA_BOLT);
    }

    private DozerDbPorts() {}
}
