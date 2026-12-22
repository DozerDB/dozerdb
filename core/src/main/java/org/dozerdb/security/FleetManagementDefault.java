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

import org.neo4j.configuration.Config;
import org.neo4j.fleetmanagement.FleetManagementSettings;
import org.neo4j.logging.InternalLog;

/**
 * Neo4j's fleet management module (the Aura console connector) is off in DozerDB unless the operator turns it on.
 * Once a token is registered it reports configuration, topology, metrics, query reports, security log entries and
 * diagnostics reports to Neo4j's Aura service, which DozerDB has not reviewed. Neo4j turns it on by default.
 */
public final class FleetManagementDefault {
    private FleetManagementDefault() {}

    /**
     * Sets {@code dbms.fleet_manager.enabled} to {@code false} when it is not set explicitly, and warns when it is set
     * to {@code true}. The module and its procedures read the setting after the edition module is built, so this must
     * run in its constructor. The warning goes to the user log, which Neo4j copies into the debug log.
     */
    public static void apply(Config config, InternalLog userLog) {
        var setting = FleetManagementSettings.fleet_manager_enabled;
        if (!config.isExplicitlySet(setting)) {
            config.set(setting, false);
            return;
        }
        if (!config.get(setting)) {
            return;
        }
        String warning = setting.name() + "=true: Neo4j's fleet management is on. Once an administrator registers a"
                + " token with fleetManagement.registerToken, this server reports its configuration, topology,"
                + " metrics, query reports, security log entries and diagnostics reports to Neo4j's Aura service."
                + " DozerDB does not support or review that service. Remove the setting to keep it off.";
        userLog.warn(warning);
    }
}
