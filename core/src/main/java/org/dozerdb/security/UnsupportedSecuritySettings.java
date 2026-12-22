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
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.graphdb.config.Setting;
import org.neo4j.logging.InternalLog;

/**
 * Neo4j security settings that DozerDB recognises only to say why they do not apply. Under strict configuration
 * validation (the default) a configured one stops startup, as a setting DozerDB does not know does; without it
 * the setting is ignored with a warning, also as there.
 */
public final class UnsupportedSecuritySettings {
    private static final List<Setting<String>> AUTHENTICATION_CACHE = List.of(
            DozerDbSettings.auth_cache_ttl,
            DozerDbSettings.auth_cache_use_ttl,
            DozerDbSettings.auth_cache_max_capacity);

    private UnsupportedSecuritySettings() {}

    public static void validate(Config config, InternalLog log) {
        for (var setting : AUTHENTICATION_CACHE) {
            if (config.get(setting) == null) continue;
            String reason = setting.name() + " is not supported: DozerDB has no authentication cache. It verifies"
                    + " every login and checks the policy for every transaction, so there is nothing to tune.";
            if (config.get(GraphDatabaseSettings.strict_config_validation))
                throw new IllegalArgumentException(reason + " Remove " + setting.name() + " from the configuration.");
            log.warn(reason + " The setting is ignored.");
        }
    }
}
