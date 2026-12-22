/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.dozerdb.procedures.adapter;

import org.dozerdb.procedures.settings.RuntimeSettings;
import org.neo4j.configuration.Config;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.configuration.SettingImpl;
import org.neo4j.graphdb.config.Setting;

/**
 * Applies a runtime setting change to the kernel's live {@link Config} the way Neo4j's own procedure does: through
 * the dynamic-by-user path, so that the setting's change listeners run (the query log's among them), the value is
 * reported as set by a user, and {@code debug.log} records who changed what. Neo4j itself refuses a setting that is
 * not dynamic and a value that fails validation; this adapter adds the unknown-setting and unparsable-value cases
 * with the same kind of message, and parses the typed text with the setting's own parser so every type and
 * constraint the manual documents applies.
 */
final class ConfigurationAdapter implements RuntimeSettings {

    private final Config config;
    private final String scope;

    /**
     * @param scope who makes the change, for the configuration's own log line ({@code <setting> changed to <value>,
     *     by <scope>})
     */
    ConfigurationAdapter(Config config, String scope) {
        this.config = config;
        this.scope = scope;
    }

    @Override
    public void set(String setting, String value) {
        protectHardenedProfile(setting);
        apply(declared(setting), value);
    }

    @Override
    public void reset(String setting) {
        protectHardenedProfile(setting);
        // A null value is how the configuration represents "not configured": the entry falls back to its default and
        // reports the default as its source.
        config.setDynamicByUser(declared(setting), null, scope);
    }

    /**
     * The runtime changes the hardened profile refuses: TLS policy settings, which take effect only from neo4j.conf
     * with a restart, and early raw query logging, whose entries carry query text with its passwords before parsing.
     */
    private void protectHardenedProfile(String setting) {
        // Optional lookup keeps this module loadable without DozerDB core. Only that core declares the profile.
        var profile = config.getDeclaredSettings().get("dbms.security.hardened");
        if (profile == null || !Boolean.TRUE.equals(config.get(profile))) {
            return;
        }
        if (setting.startsWith("dbms.ssl.policy.")) {
            throw new IllegalArgumentException("dbms.security.hardened requires TLS policy changes in neo4j.conf "
                    + "followed by a restart; runtime change or reset refused for '" + setting + "'");
        }
        if (setting.equals(GraphDatabaseSettings.log_queries_early_raw_logging_enabled.name())) {
            throw new IllegalArgumentException("dbms.security.hardened refuses early raw query logging; runtime "
                    + "change or reset refused for '" + setting + "'");
        }
    }

    private <T> void apply(SettingImpl<T> setting, String value) {
        T parsed;
        try {
            parsed = setting.parse(value);
        } catch (RuntimeException e) {
            // Not chained as the cause: the client is shown the root cause's message, which would lose the setting.
            throw new IllegalArgumentException(
                    "Invalid value '" + value + "' for setting '" + setting.name() + "': " + e.getMessage());
        }
        config.setDynamicByUser(setting, parsed, scope);
    }

    @SuppressWarnings("unchecked")
    private SettingImpl<Object> declared(String name) {
        Setting<Object> setting = config.getDeclaredSettings().get(name);
        if (setting == null) {
            throw new IllegalArgumentException("Unknown setting '" + name + "': no such setting is declared.");
        }
        return (SettingImpl<Object>) setting;
    }
}
