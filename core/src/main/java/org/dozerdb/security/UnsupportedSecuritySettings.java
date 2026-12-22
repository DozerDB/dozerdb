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
import org.neo4j.configuration.Config;
import org.neo4j.configuration.DozerDbSettings;
import org.neo4j.configuration.GraphDatabaseInternalSettings;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.configuration.connectors.BoltConnector;
import org.neo4j.graphdb.config.Setting;
import org.neo4j.logging.InternalLog;

/**
 * Neo4j security settings that DozerDB recognises only to say why they do not apply. Under strict configuration
 * validation (the default) a configured one stops startup, as a setting DozerDB does not know does; without it
 * the setting is ignored with a warning, also as there. {@code server.bolt.unix_socket_auth=false} is a valid Neo4j
 * value, so it never stops a start outside the hardened profile: it is ignored with a warning in both logs.
 */
public final class UnsupportedSecuritySettings {
    private static final List<Setting<String>> AUTHENTICATION_CACHE = List.of(
            DozerDbSettings.auth_cache_ttl,
            DozerDbSettings.auth_cache_use_ttl,
            DozerDbSettings.auth_cache_max_capacity);

    private UnsupportedSecuritySettings() {}

    public static void validate(Config config, InternalLog log, InternalLog userLog) {
        if (!config.get(BoltConnector.enable_unix_socket_auth)) {
            String ignored = BoltConnector.enable_unix_socket_auth.name() + "=false is ignored: DozerDB authenticates"
                    + " every connection on the Bolt Unix socket. Remove the setting; "
                    + DozerDbSettings.security_hardened.name() + " refuses to start with it.";
            log.warn(ignored);
            userLog.warn(ignored);
        }
        for (var setting : AUTHENTICATION_CACHE) {
            if (config.get(setting) == null) continue;
            String reason = setting.name() + " is not supported: DozerDB has no authentication cache. It verifies"
                    + " every login and checks the policy for every transaction, so there is nothing to tune.";
            if (config.get(GraphDatabaseSettings.strict_config_validation))
                throw new IllegalArgumentException(reason + " Remove " + setting.name() + " from the configuration.");
            log.warn(reason + " The setting is ignored.");
        }
    }

    /**
     * Turns off Neo4j's security-aware planning when it is configured on, with one warning in each log. The planner
     * would add traverse predicates built from access-mode hints that DozerDB's access modes do not provide yet, so a
     * user without full traverse would lose rows and negated checks such as {@code NOT EXISTS} would invert. Neo4j
     * reads the setting when a database's query engine is built, so this must run before any database starts. The
     * server starts in every profile. The warning goes to the user log only: Neo4j copies user log messages into the
     * debug log ({@code internal.server.logs.user.duplication_to_debug}, on by default), so it appears once in each.
     */
    public static void ignoreSecurityAwarePlanner(Config config, InternalLog userLog) {
        var setting = GraphDatabaseInternalSettings.security_aware_planner_ast_predicate_inserter_enabled;
        if (!config.get(setting)) {
            return;
        }
        config.set(setting, false);
        String ignored = "`" + setting.name() + "=true` is not implemented in DozerDB yet and is ignored:"
                + " security-aware planning stays off. Remove the setting to silence this warning. Support is"
                + " planned; see \"Differences from Neo4j\".";
        userLog.warn(ignored);
    }
}
