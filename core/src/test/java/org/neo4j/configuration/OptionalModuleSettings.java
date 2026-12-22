/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.neo4j.configuration;

import static org.neo4j.configuration.SettingValueParsers.PATH;

import java.nio.file.Path;
import org.neo4j.graphdb.config.Setting;

/**
 * Settings that an optional DozerDB module declares, for tests of core code that reads them by name: the metrics
 * directory, which the metrics plugin declares. The builder that registers a settings class is package-private in
 * Neo4j's {@link Config}, so it is reached from this package.
 */
public final class OptionalModuleSettings implements SettingsDeclaration {
    /** {@code server.directories.metrics}, as the metrics plugin declares it. */
    public static final Setting<Path> metrics_directory = SettingImpl.newBuilder(
                    "server.directories.metrics", PATH, Path.of("metrics"))
            .setDependency(GraphDatabaseSettings.neo4j_home)
            .immutable()
            .build();

    /** A configuration builder that also declares these settings. */
    public static Config.Builder declaring() {
        return Config.newBuilder().addSettingsClass(OptionalModuleSettings.class);
    }
}
