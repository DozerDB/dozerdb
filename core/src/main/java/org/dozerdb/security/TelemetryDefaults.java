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

import java.util.regex.Pattern;
import org.neo4j.configuration.Config;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.logging.InternalLog;
import org.neo4j.server.configuration.ServerSettings;

/**
 * DozerDB sends no telemetry: Neo4j's usage report, and the consent the server gives its clients to report, are off
 * unless the operator turns them on, and the default content security policy of Browser's pages no longer allows the
 * reporting services and remote fonts that Neo4j Browser loads. Neo4j turns all three on by default. The
 * configuration file DozerDB ships turns the report off too; this covers a server whose configuration came from
 * somewhere else, such as the plugin in an existing Neo4j.
 */
public final class TelemetryDefaults {
    private static final Pattern REPORTING_HOSTS = Pattern.compile(
            " (?:cdn\\.segment\\.com|api\\.segment\\.io|canny\\.io|api\\.canny\\.io|fonts\\.googleapis\\.com"
                    + "|fonts\\.gstatic\\.com)(?=[ ;]|$)");

    private TelemetryDefaults() {}

    /**
     * Sets {@code dbms.usage_report.enabled} and {@code client.allow_telemetry} to {@code false} and takes the hosts out
     * of {@code dbms.security.http_static_content_security_policy_header}, each only where it is not set explicitly,
     * and warns when the usage report is set to {@code true}. Neo4j's reporter and web server read these settings when
     * they start, after the edition module is built, so this must run in its constructor.
     */
    public static void apply(Config config, InternalLog userLog) {
        if (!config.isExplicitlySet(ServerSettings.allow_telemetry)) {
            config.set(ServerSettings.allow_telemetry, false);
        }
        var policy = ServerSettings.http_static_content_security_policy;
        if (!config.isExplicitlySet(policy)) {
            config.set(policy, REPORTING_HOSTS.matcher(config.get(policy)).replaceAll(""));
        }
        var report = GraphDatabaseSettings.udc_enabled;
        if (!config.isExplicitlySet(report)) {
            config.set(report, false);
        } else if (config.get(report)) {
            userLog.warn(report.name() + "=true: this server sends Neo4j's usage report to Neo4j once a day. DozerDB"
                    + " does not use it. Remove the setting to keep it off.");
        }
    }
}
