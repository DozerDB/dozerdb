/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.dozerdb.procedures;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.configuration.connectors.BoltConnector;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.exceptions.ClientException;

/** Exercise the packaged procedure extension through native authentication, without fabricated contexts. */
class NativeAdminProcedureIT {
    @Test
    void readerCannotChangeRuntimeConfigurationAndAdministratorCan() {
        try (var server = ProcedureServers.start(builder ->
                builder.withConfig(BoltConnector.enabled, true).withConfig(GraphDatabaseSettings.auth_enabled, true))) {
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
                system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'admin-password-123'")
                        .consume();
            }
            try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "admin-password-123"));
                    var system = admin.session(SessionConfig.forDatabase("system"));
                    var adminGraph = admin.session(SessionConfig.forDatabase("neo4j"))) {
                system.run("CREATE USER reader1 SET PASSWORD 'reader-password-123' CHANGE NOT REQUIRED")
                        .consume();
                system.run("GRANT ROLE reader TO reader1").consume();
                system.run("GRANT SHOW SETTING db.logs.query.enabled ON DBMS TO reader")
                        .consume();
                adminGraph
                        .run("CALL dbms.setConfigValue('db.logs.query.enabled', 'VERBOSE')")
                        .consume();
                try (var reader = GraphDatabase.driver(
                                server.boltURI(), AuthTokens.basic("reader1", "reader-password-123"));
                        var graph = reader.session(SessionConfig.forDatabase("neo4j"));
                        var readerSystem = reader.session(SessionConfig.forDatabase("system"))) {
                    assertEquals(
                            "VERBOSE",
                            graph.run("SHOW SETTINGS 'db.logs.query.enabled' YIELD value RETURN value")
                                    .single()
                                    .get("value")
                                    .asString());
                    assertEquals(
                            "VERBOSE",
                            readerSystem
                                    .run("SHOW SETTINGS 'db.logs.query.enabled' YIELD value RETURN value")
                                    .single()
                                    .get("value")
                                    .asString());
                    assertEquals(
                            "Neo.ClientError.Security.Forbidden",
                            assertThrows(
                                            ClientException.class,
                                            () -> graph.run("CALL dbms.setConfigValue('db.logs.query.enabled', 'OFF')")
                                                    .consume())
                                    .code());
                    assertThrows(
                            ClientException.class,
                            () -> readerSystem
                                    .run("CALL dbms.setConfigValue('db.logs.query.enabled', 'OFF')")
                                    .consume());
                }
                assertEquals(
                        "VERBOSE",
                        adminGraph
                                .run("CALL dbms.listConfig('db.logs.query.enabled') YIELD value RETURN value")
                                .single()
                                .get("value")
                                .asString());
                adminGraph
                        .run("CALL dbms.setConfigValue('db.logs.query.enabled', 'INFO')")
                        .consume();
                assertEquals(
                        "INFO",
                        adminGraph
                                .run("CALL dbms.listConfig('db.logs.query.enabled') YIELD value RETURN value")
                                .single()
                                .get("value")
                                .asString());
            }
        }
    }
}
