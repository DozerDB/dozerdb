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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.neo4j.configuration.Config;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.harness.DozerDbBuilders;
import org.neo4j.logging.AssertableLogProvider;
import org.neo4j.server.configuration.ServerSettings;

/** Neo4j's reporting is off, and Browser's pages may not load its services, unless the configuration says so. */
class TelemetryDefaultsTest {
    private final AssertableLogProvider logs = new AssertableLogProvider();

    private Config applied(Config config) {
        TelemetryDefaults.apply(config, logs.getLog(TelemetryDefaults.class));
        return config;
    }

    @Test
    void bothAreOffWhenNothingIsSet() {
        assertTrue(Config.defaults().get(GraphDatabaseSettings.udc_enabled), "Neo4j's own default changed");
        var config = applied(Config.defaults());
        assertFalse(config.get(GraphDatabaseSettings.udc_enabled));
        assertFalse(config.get(ServerSettings.allow_telemetry));
        assertEquals("", logs.serialize());
    }

    @Test
    void browserPagesMayNotLoadReportingServicesOrRemoteFonts() {
        var policy = ServerSettings.http_static_content_security_policy;
        assertTrue(Config.defaults().get(policy).contains("cdn.segment.com"), "Neo4j's own default changed");
        assertEquals(
                "default-src 'self'; script-src 'self'; img-src 'self' guides.neo4j.com data:; "
                        + "style-src 'self' 'unsafe-inline'; font-src 'self'; base-uri 'none'; object-src 'none'; "
                        + "frame-ancestors 'none'; connect-src 'self' ws: wss: http: https:",
                applied(Config.defaults()).get(policy));
        var own = "script-src 'self' canny.io";
        assertEquals(own, applied(Config.defaults(policy, own)).get(policy));
    }

    @Test
    void anExplicitTrueIsKeptAndTheReportWarns() {
        var config = applied(Config.newBuilder()
                .set(GraphDatabaseSettings.udc_enabled, true)
                .set(ServerSettings.allow_telemetry, true)
                .build());
        assertTrue(config.get(GraphDatabaseSettings.udc_enabled));
        assertTrue(config.get(ServerSettings.allow_telemetry));
        assertTrue(logs.serialize().contains("dbms.usage_report.enabled=true"), logs.serialize());
    }

    @Test
    void aRunningServerShowsBothOff() {
        try (var server = DozerDbBuilders.newInProcessBuilder()
                        .withDisabledServer()
                        .withConfig(GraphDatabaseSettings.auth_enabled, false)
                        .build();
                var driver = GraphDatabase.driver(server.boltURI(), AuthTokens.none());
                var session = driver.session()) {
            var values = session.run(
                            "SHOW SETTINGS YIELD name, value WHERE name IN $names RETURN value",
                            Map.of("names", List.of("dbms.usage_report.enabled", "client.allow_telemetry")))
                    .list(row -> row.get(0).asString());
            assertEquals(List.of("false", "false"), values);
        }
    }
}
