/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.neo4j.kernel.impl.database;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.neo4j.configuration.GraphDatabaseInternalSettings;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.configuration.connectors.BoltConnectorInternalSettings;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.harness.DozerDbBuilders;

/**
 * The Bolt Unix domain socket of this line: the loopback connector behind the internal settings
 * `internal.dbms.loopback_enabled` and `internal.dbms.loopback_file`, off by default. It is driven by a minimal
 * independent Bolt 4.4 client (the drivers have no Unix socket transport). The socket uses the same authentication
 * manager and native policy as the TCP connector, for the system database and for graph databases.
 */
class UnixSocketAuthorizationIntegrationTest {
    private static final String PASSWORD = "limited-password-123";

    /** A Bolt response: its signature and its first field. */
    record Message(int signature, Object field) {
        String code() {
            return field instanceof Map<?, ?> map ? String.valueOf(map.get("code")) : null;
        }
    }

    /** Just enough of Bolt 4.4 and PackStream for HELLO, RUN, PULL and their responses. */
    static final class BoltClient implements AutoCloseable {
        private final SocketChannel channel;

        BoltClient(Path socket) throws IOException {
            channel = SocketChannel.open(StandardProtocolFamily.UNIX);
            channel.connect(UnixDomainSocketAddress.of(socket));
            write(new byte[] {0x60, 0x60, (byte) 0xB0, 0x17, 0, 0, 4, 4, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0});
            var version = read(4);
            assertEquals(4, version[3], "negotiated major version");
            assertEquals(4, version[2], "negotiated minor version");
        }

        Message hello(Map<String, Object> auth) throws IOException {
            var extra = new LinkedHashMap<String, Object>();
            extra.put("user_agent", "dozerdb-socket-probe/1");
            extra.putAll(auth);
            send(0x01, extra);
            return receive();
        }

        /** RUN then PULL; returns the first column of each record, or the FAILURE. */
        Object run(String database, String query) throws IOException {
            send(0x10, query, Map.of(), Map.of("db", database));
            send(0x3F, Map.of("n", -1L));
            var run = receive();
            if (run.signature() != 0x70) {
                receive(); // IGNORED for the PULL
                send(0x0F); // RESET after FAILURE
                receive();
                return run;
            }
            var values = new ArrayList<Object>();
            Message next;
            while ((next = receive()).signature() == 0x71) values.add(((List<?>) next.field()).get(0));
            return next.signature() == 0x70 ? values : next;
        }

        private void send(int signature, Object... fields) throws IOException {
            var body = new ByteArrayOutputStream();
            body.write(0xB0 | fields.length);
            body.write(signature);
            for (var field : fields) pack(body, field);
            var bytes = body.toByteArray();
            var chunk = ByteBuffer.allocate(bytes.length + 4);
            chunk.putShort((short) bytes.length).put(bytes).putShort((short) 0).flip();
            while (chunk.hasRemaining()) channel.write(chunk);
        }

        private Message receive() throws IOException {
            var message = new ByteArrayOutputStream();
            int size;
            while ((size = ByteBuffer.wrap(read(2)).getShort() & 0xFFFF) != 0) message.write(read(size));
            var buffer = ByteBuffer.wrap(message.toByteArray());
            int marker = buffer.get() & 0xFF;
            int signature = buffer.get() & 0xFF;
            return new Message(signature, (marker & 0x0F) > 0 ? unpack(buffer) : null);
        }

        private static void pack(ByteArrayOutputStream out, Object value) throws IOException {
            if (value instanceof String text) {
                var bytes = text.getBytes(StandardCharsets.UTF_8);
                if (bytes.length < 16) out.write(0x80 | bytes.length);
                else {
                    out.write(0xD1);
                    out.write(bytes.length >> 8);
                    out.write(bytes.length);
                }
                out.write(bytes);
            } else if (value instanceof Long number) {
                out.write(0xCB);
                out.write(ByteBuffer.allocate(8).putLong(number).array());
            } else if (value instanceof Map<?, ?> map) {
                out.write(0xA0 | map.size());
                for (var entry : map.entrySet()) {
                    pack(out, entry.getKey());
                    pack(out, entry.getValue());
                }
            } else {
                throw new IllegalArgumentException(String.valueOf(value));
            }
        }

        private static Object unpack(ByteBuffer in) {
            int marker = in.get() & 0xFF;
            int high = marker & 0xF0;
            if (marker < 0x80) return (long) marker;
            if (marker >= 0xF0) return (long) (byte) marker;
            if (high == 0x80) return string(in, marker & 0x0F);
            if (high == 0x90) return list(in, marker & 0x0F);
            if (high == 0xA0) return map(in, marker & 0x0F);
            if (high == 0xB0) {
                in.get(); // structure tag
                return list(in, marker & 0x0F);
            }
            return switch (marker) {
                case 0xC0 -> null;
                case 0xC1 -> in.getDouble();
                case 0xC2 -> false;
                case 0xC3 -> true;
                case 0xC8 -> (long) in.get();
                case 0xC9 -> (long) in.getShort();
                case 0xCA -> (long) in.getInt();
                case 0xCB -> in.getLong();
                case 0xD0 -> string(in, in.get() & 0xFF);
                case 0xD1 -> string(in, in.getShort() & 0xFFFF);
                case 0xD2 -> string(in, in.getInt());
                case 0xD4 -> list(in, in.get() & 0xFF);
                case 0xD5 -> list(in, in.getShort() & 0xFFFF);
                case 0xD8 -> map(in, in.get() & 0xFF);
                case 0xD9 -> map(in, in.getShort() & 0xFFFF);
                default -> throw new IllegalStateException("Unsupported PackStream marker " + marker);
            };
        }

        private static String string(ByteBuffer in, int size) {
            var bytes = new byte[size];
            in.get(bytes);
            return new String(bytes, StandardCharsets.UTF_8);
        }

        private static List<Object> list(ByteBuffer in, int size) {
            var values = new ArrayList<Object>();
            for (int i = 0; i < size; i++) values.add(unpack(in));
            return values;
        }

        private static Map<String, Object> map(ByteBuffer in, int size) {
            var values = new LinkedHashMap<String, Object>();
            for (int i = 0; i < size; i++) values.put((String) unpack(in), unpack(in));
            return values;
        }

        private void write(byte[] bytes) throws IOException {
            var buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) channel.write(buffer);
        }

        private byte[] read(int size) throws IOException {
            var buffer = ByteBuffer.allocate(size);
            while (buffer.hasRemaining()) {
                if (channel.read(buffer) < 0) throw new IOException("connection closed by the server");
            }
            return buffer.array();
        }

        @Override
        public void close() throws IOException {
            channel.close();
        }
    }

    private static Path socketPath() {
        // macOS limits a socket path to 104 bytes, so the socket lives directly under /tmp.
        return Path.of("/tmp", "dozerdb-probe-" + UUID.randomUUID().toString().substring(0, 8) + ".sock");
    }

    private static Map<String, Object> basic(String user, String password) {
        return Map.of("scheme", "basic", "principal", user, "credentials", password);
    }

    /**
     * Neo4j describes the loopback connector as one whose authenticated users run without security restrictions.
     * DozerDB authenticates it with the native security provider, so the caller's own policy applies: the socket
     * is never an unrestricted route while authentication is enabled.
     */
    @Test
    void theSocketAuthenticatesAndAppliesTheCallersOwnPolicy() throws Exception {
        var socket = socketPath();
        try (var server = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(BoltConnectorInternalSettings.enable_loopback_auth, true)
                .withConfig(BoltConnectorInternalSettings.unsupported_loopback_listen_file, socket)
                .build()) {
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
                system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'admin-password-123'")
                        .consume();
            }
            try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "admin-password-123"));
                    var system = admin.session(SessionConfig.forDatabase("system"));
                    var graph = admin.session(SessionConfig.forDatabase("neo4j"))) {
                graph.run("CREATE (:Public), (:Secret)").consume();
                for (var statement : List.of(
                        "CREATE USER limited SET PASSWORD '" + PASSWORD + "' CHANGE NOT REQUIRED",
                        "CREATE ROLE limited_role",
                        "GRANT MATCH {*} ON GRAPH neo4j NODES Public TO limited_role",
                        "GRANT ROLE limited_role TO limited")) {
                    system.run(statement).consume();
                }
            }
            assertTrue(Files.exists(socket), "socket file " + socket);
            for (var refused : List.<Map<String, Object>>of(
                    Map.of("scheme", "none"), basic("limited", "wrong-password-123"), basic("nobody", PASSWORD))) {
                try (var client = new BoltClient(socket)) {
                    var failure = client.hello(refused);
                    assertEquals(0x7F, failure.signature(), String.valueOf(failure.field()));
                    assertTrue(failure.code().startsWith("Neo.ClientError.Security."), failure.code());
                }
            }
            try (var client = new BoltClient(socket)) {
                assertEquals(0x70, client.hello(basic("limited", PASSWORD)).signature());
                // On this line the socket serves graph databases too: the caller's own policy filters and refuses.
                assertEquals(List.of(1L), client.run("neo4j", "MATCH (n) RETURN count(n)"));
                var write = (Message) client.run("neo4j", "CREATE (:Forbidden)");
                assertEquals("Neo.ClientError.Security.Forbidden", write.code());
                for (var statement : List.of("SHOW USERS", "CREATE ROLE socket_forbidden", "SHOW PRIVILEGES")) {
                    var refused = (Message) client.run("system", statement);
                    assertEquals("Neo.ClientError.Security.Forbidden", refused.code(), statement);
                }
            }
            try (var client = new BoltClient(socket)) {
                // Positive control: an administrator administers through the same socket.
                assertEquals(
                        0x70, client.hello(basic("neo4j", "admin-password-123")).signature());
                assertEquals(List.of(2L), client.run("neo4j", "MATCH (n) RETURN count(n)"));
                assertEquals(List.of(2L), client.run("system", "SHOW USERS YIELD user RETURN count(user)"));
                assertEquals(
                        List.of(),
                        client.run("system", "SHOW ROLES YIELD role WHERE role = 'socket_forbidden' RETURN role"));
            }
        } finally {
            Files.deleteIfExists(socket);
        }
    }

    /**
     * With authentication disabled the socket, like every other route, admits any client without credentials. Role
     * administration fails as on the Bolt connector, because no native policy exists without authentication. This
     * characterizes the behaviour; it is not a supported deployment.
     */
    @Test
    void withAuthenticationDisabledTheSocketAdmitsEveryClientLikeBolt() throws Exception {
        var socket = socketPath();
        try (var server = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, false)
                .withConfig(BoltConnectorInternalSettings.enable_loopback_auth, true)
                .withConfig(BoltConnectorInternalSettings.unsupported_loopback_listen_file, socket)
                .build()) {
            assertTrue(Files.exists(socket), "socket file " + socket);
            try (var client = new BoltClient(socket)) {
                assertEquals(0x70, client.hello(Map.of("scheme", "none")).signature());
                assertEquals(
                        List.of("neo4j", "system"),
                        client.run("system", "SHOW DATABASES YIELD name RETURN name ORDER BY name"));
                var administration = (Message) client.run("system", "CREATE ROLE socket_without_authentication");
                assertEquals("Neo.ClientError.Statement.ArgumentError", administration.code());
                assertTrue(
                        String.valueOf(administration.field()).contains("dbms.security.auth_enabled"),
                        String.valueOf(administration.field()));
                assertEquals(List.of(0L), client.run("neo4j", "MATCH (n) RETURN count(n)"));
            }
        } finally {
            Files.deleteIfExists(socket);
        }
    }

    /**
     * The deployment blocks are decided from configuration whatever the route: an administrator on the socket is
     * refused the blocked database commands as on Bolt, and the databases are unchanged.
     */
    @Test
    void theDeploymentBlocksRefuseAnAdministratorOnTheSocket() throws Exception {
        var socket = socketPath();
        try (var server = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(GraphDatabaseInternalSettings.block_create_drop_database, true)
                .withConfig(GraphDatabaseInternalSettings.block_start_stop_database, true)
                .withConfig(GraphDatabaseInternalSettings.block_alter_database, true)
                .withConfig(BoltConnectorInternalSettings.enable_loopback_auth, true)
                .withConfig(BoltConnectorInternalSettings.unsupported_loopback_listen_file, socket)
                .build()) {
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
                system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'admin-password-123'")
                        .consume();
            }
            assertTrue(Files.exists(socket), "socket file " + socket);
            try (var client = new BoltClient(socket)) {
                assertEquals(
                        0x70, client.hello(basic("neo4j", "admin-password-123")).signature());
                for (var command : List.of(
                        "CREATE DATABASE blockeddb",
                        "DROP DATABASE neo4j",
                        "STOP DATABASE neo4j",
                        "ALTER DATABASE neo4j SET ACCESS READ ONLY")) {
                    var refused = (Message) client.run("system", command);
                    assertEquals(0x7F, refused.signature(), command);
                    assertTrue(String.valueOf(refused.field()).contains("blocked"), String.valueOf(refused.field()));
                }
                assertEquals(
                        List.of("online"),
                        client.run("system", "SHOW DATABASE neo4j YIELD requestedStatus RETURN requestedStatus"));
                assertEquals(
                        List.of("read-write"), client.run("system", "SHOW DATABASE neo4j YIELD access RETURN access"));
                assertEquals(List.of(), client.run("system", "SHOW DATABASE blockeddb YIELD name RETURN name"));
            }
        } finally {
            Files.deleteIfExists(socket);
        }
    }
}
