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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.util.List;
import java.util.Map;
import org.dozerdb.test.WaitLimit;
import org.junit.jupiter.api.Test;
import org.neo4j.configuration.DozerDbSettings;
import org.neo4j.configuration.GraphDatabaseInternalSettings;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.configuration.connectors.BoltConnector;
import org.neo4j.configuration.connectors.HttpConnector;
import org.neo4j.configuration.connectors.HttpsConnector;
import org.neo4j.configuration.helpers.PortBindException;
import org.neo4j.configuration.helpers.SocketAddress;
import org.neo4j.driver.AccessMode;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.Value;
import org.neo4j.driver.exceptions.Neo4jException;
import org.neo4j.harness.DozerDbBuilders;
import org.neo4j.harness.DozerDbPorts;
import org.neo4j.harness.Neo4j;

/**
 * The separate server-side routing listener ({@code dbms.routing.enabled}) keeps Neo4j's default: it is open unless
 * the operator turns it off, and with authentication enabled it refuses every login. The hardened profile does not
 * start with it open. Driver routing ({@code neo4j://}) is answered by the Bolt connector whatever the setting.
 */
class RoutingListenerIntegrationTest {
    private static final String PASSWORD = "routing-canary-123";

    @Test
    void byDefaultTheListenerIsOpenAndRefusesEveryLogin(@org.junit.jupiter.api.io.TempDir java.nio.file.Path logs)
            throws Exception {
        var log = SecurityLogFile.in(logs);
        try (var server = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                .build()) {
            var address = DozerDbPorts.routingAddress(server);
            assertNotNull(address, "the routing listener is not open although dbms.routing.enabled was never set");
            assertTrue(accepts(address.getPort()), "the registered routing listener does not accept connections");
            assertEquals("true", setting(server, "dbms.routing.enabled"));
            try (var driver = GraphDatabase.driver(
                            URI.create("bolt://localhost:" + address.getPort()), AuthTokens.basic("neo4j", "neo4j"));
                    var session = driver.session(SessionConfig.forDatabase("system"))) {
                var refusal = assertThrows(
                        Neo4jException.class, () -> session.run("RETURN 1").consume());
                assertEquals("Neo.ClientError.Security.Unauthorized", refusal.code(), refusal.getMessage());
                assertTrue(refusal.getMessage().contains("routing connector"), refusal.getMessage());
            }
            // The refusal is a security event: it is in the security log, without the attempted credentials.
            String line = log.await("action=AUTHENTICATION_FAILURE", "reason=ROUTING_CONNECTOR", "provider=routing");
            assertTrue(line.contains("outcome=DENIED"), line);
            assertFalse(log.text().contains("AUTHENTICATION_SUCCESS"), log.text());
        }
    }

    /**
     * The routing address is named, so that the test knows which port would have been opened, and the test holds
     * that port of 127.0.0.1 bound (not listening) while the server starts: no other process can listen on that
     * address and port meanwhile, and a server that tried to open the routing listener there would fail its start.
     * The server registers no routing listener; the port is released only for the probe, which connects to the first
     * address of {@code localhost} (127.0.0.1), so that a listener the server opened on 127.0.0.1 or on the wildcard
     * address would answer it.
     */
    @Test
    void turnedOffTheListenerPortIsNotOpen() throws Exception {
        var reservation = reservedPort();
        int port = reservation.getLocalPort();
        try (var server = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.routing_enabled, false)
                .withConfig(GraphDatabaseSettings.routing_listen_address, new SocketAddress("127.0.0.1", port))
                .build()) {
            assertNull(DozerDbPorts.routingAddress(server), "the server registered a routing listener");
            assertEquals("false", setting(server, "dbms.routing.enabled"));
            reservation.close();
            assertFalse(accepts(port), "the routing listener is open although dbms.routing.enabled=false");
        } finally {
            reservation.close();
        }
    }

    /** The control of the test above: a server that opens the routing listener on the held port fails its start. */
    @Test
    void anOpenListenerOnTheHeldPortFailsTheStart() throws Exception {
        try (var reservation = reservedPort()) {
            int port = reservation.getLocalPort();
            var failure = assertThrows(Throwable.class, () -> {
                try (var server = DozerDbBuilders.newInProcessBuilder()
                        .withDisabledServer()
                        .withConfig(GraphDatabaseSettings.routing_enabled, true)
                        .withConfig(GraphDatabaseSettings.routing_listen_address, new SocketAddress("127.0.0.1", port))
                        .build()) {}
            });
            // Neo4j's bind failure, for the held address, among the causes of the failed start.
            assertThat(causes(failure))
                    .as("the causes of the failed start")
                    .anySatisfy(cause -> assertThat(cause)
                            .isInstanceOf(PortBindException.class)
                            .hasMessageContaining("127.0.0.1:" + port));
        }
    }

    /** Neo4j's default leaves the listener open, so a hardened configuration must turn it off to start. */
    @Test
    void theHardenedProfileDoesNotStartWithTheListenerLeftAtItsDefault() {
        assertThatThrownBy(() -> {
                    try (var server = DozerDbBuilders.newInProcessBuilder()
                            .withConfig(HttpConnector.enabled, false)
                            .withConfig(HttpsConnector.enabled, false)
                            .withConfig(GraphDatabaseSettings.auth_enabled, true)
                            .withConfig(DozerDbSettings.security_hardened, true)
                            .withConfig(BoltConnector.enabled, false)
                            .withConfig(BoltConnector.enable_discovery, false)
                            .withConfig(GraphDatabaseInternalSettings.enable_aura_profile, false)
                            .build()) {}
                })
                .hasStackTraceContaining("hardened requires dbms.routing.enabled=false");
    }

    @Test
    void driverRoutingWorksThroughTheBoltConnectorWithTheListenerOpen() throws Exception {
        try (var server = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .build()) {
            assertNotNull(DozerDbPorts.routingAddress(server));
            routesThroughBolt(server, "Default");
        }
    }

    @Test
    void driverRoutingWorksThroughTheBoltConnectorWithTheListenerTurnedOff() throws Exception {
        try (var server = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(GraphDatabaseSettings.routing_enabled, false)
                .build()) {
            assertNull(DozerDbPorts.routingAddress(server));
            routesThroughBolt(server, "Off");
        }
    }

    /**
     * A {@code neo4j://} driver writes and reads through sessions that name the database and through one that names
     * none (which resolves the home database), and the routing table it receives names only the Bolt connector.
     */
    private static void routesThroughBolt(Neo4j server, String label) {
        int bolt = server.boltURI().getPort();
        try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
            system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO '" + PASSWORD + "'")
                    .consume();
        }
        try (var driver =
                GraphDatabase.driver(URI.create("neo4j://localhost:" + bolt), AuthTokens.basic("neo4j", PASSWORD))) {
            driver.verifyConnectivity();
            try (var write = driver.session(SessionConfig.builder()
                    .withDatabase("neo4j")
                    .withDefaultAccessMode(AccessMode.WRITE)
                    .build())) {
                write.executeWrite(tx -> tx.run("CREATE (:Routed {label: $label, value: 7})", Map.of("label", label))
                        .consume());
            }
            try (var read = driver.session(SessionConfig.builder()
                    .withDatabase("neo4j")
                    .withDefaultAccessMode(AccessMode.READ)
                    .build())) {
                assertEquals(7, value(read, label));
            }
            for (int session = 0; session < 3; session++) {
                try (var home = driver.session(SessionConfig.builder()
                        .withDefaultAccessMode(AccessMode.READ)
                        .build())) {
                    assertEquals(7, value(home, label), "a session that names no database reads the home database");
                }
            }
            try (var system = driver.session(SessionConfig.forDatabase("system"))) {
                // The routing table a driver receives (it sends the address it dialled as the routing context)
                // names the Bolt connector for every role and nothing else.
                var table = system.run(
                                "CALL dbms.routing.getRoutingTable({address: $address}, 'neo4j')",
                                Map.of("address", "localhost:" + bolt))
                        .single();
                var addresses = table.get("servers")
                        .asList(entry -> entry.get("addresses").asList(Value::asString));
                assertEquals(3, addresses.size(), addresses.toString());
                for (List<String> role : addresses) {
                    assertEquals(1, role.size(), addresses.toString());
                    assertTrue(role.get(0).endsWith(":" + bolt), addresses.toString());
                }
            }
        }
    }

    private static int value(org.neo4j.driver.Session session, String label) {
        return session.executeRead(
                tx -> tx.run("MATCH (n:Routed {label: $label}) RETURN n.value AS value", Map.of("label", label))
                        .single()
                        .get("value")
                        .asInt());
    }

    /** The effective value of a setting, as the server reports it to an administrator. */
    private static String setting(Neo4j server, String name) {
        try (var tx = server.defaultDatabaseService().beginTx()) {
            return (String)
                    tx.execute("SHOW SETTINGS YIELD name, value WHERE name = $name RETURN value", Map.of("name", name))
                            .next()
                            .get("value");
        }
    }

    /**
     * A free port of 127.0.0.1, held bound and not listening until the socket is closed: it accepts no connection,
     * and no socket can listen on that address and port meanwhile (the address is not shared, so a server that binds
     * it with {@code SO_REUSEADDR}, as Neo4j's connectors do, still fails).
     */
    private static Socket reservedPort() throws IOException {
        var socket = new Socket();
        socket.setReuseAddress(false);
        socket.bind(new InetSocketAddress("127.0.0.1", 0));
        return socket;
    }

    /** The throwable and its causes, outermost first. */
    private static List<Throwable> causes(Throwable failure) {
        var causes = new java.util.ArrayList<Throwable>();
        for (Throwable cause = failure; cause != null && !causes.contains(cause); cause = cause.getCause()) {
            causes.add(cause);
        }
        return causes;
    }

    private static boolean accepts(int port) {
        try (var socket = new Socket()) {
            socket.connect(new InetSocketAddress("localhost", port), (int) WaitLimit.MILLIS);
            return true;
        } catch (IOException refused) {
            return false;
        }
    }
}
