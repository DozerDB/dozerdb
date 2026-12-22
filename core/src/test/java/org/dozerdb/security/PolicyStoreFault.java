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

import java.util.function.Consumer;
import org.neo4j.dbms.api.DatabaseManagementService;
import org.neo4j.graphdb.Label;
import org.neo4j.graphdb.Node;
import org.neo4j.kernel.internal.GraphDatabaseAPI;
import org.neo4j.kernel.internal.event.GlobalTransactionEventListeners;

/** Simulate store damage outside normal commits on an isolated test server. */
public final class PolicyStoreFault {
    private PolicyStoreFault() {}

    public static void inject(DatabaseManagementService dbms, Consumer<Node> fault) {
        var system = (GraphDatabaseAPI) dbms.database("system");
        var listeners = system.getDependencyResolver().resolveDependency(GlobalTransactionEventListeners.class);
        var guard = listeners.getDatabaseTransactionEventListeners("system").stream()
                .filter(listener -> listener.getClass().getEnclosingClass() == NativePolicy.class)
                .findFirst()
                .orElseThrow();
        // The live guard now rejects corruption. Restore it before observing login or restart behavior.
        listeners.unregisterTransactionEventListener("system", guard);
        try (var tx = system.beginTx()) {
            fault.accept(tx.findNode(Label.label("DozerSecurityPolicy"), "id", "native"));
            tx.commit();
        } finally {
            listeners.registerTransactionEventListener("system", guard);
        }
    }
}
