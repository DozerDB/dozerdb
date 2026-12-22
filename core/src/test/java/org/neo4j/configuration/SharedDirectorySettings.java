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
 * A path setting as a plugin or a later Neo4j may declare one, for tests of core code that protects every
 * configured path without naming its setting. Its built-in default is an absolute path outside the home, in the
 * system temporary directory: Neo4j 5.26 declares no such default other than the home itself. The builder that
 * registers a settings class is package-private in Neo4j's {@link Config}, so it is reached from this package.
 */
public final class SharedDirectorySettings implements SettingsDeclaration {
    /** Where a module spools files unless configured: a directory in the system temporary directory. */
    @Internal
    public static final Setting<Path> spool_directory = SettingImpl.newBuilder(
                    "internal.dozerdb.test.spool_path",
                    PATH,
                    Path.of(System.getProperty("java.io.tmpdir"), "dozerdb-test-spool")
                            .toAbsolutePath())
            .build();

    /** A configuration builder that also declares this setting. */
    public static Config.Builder declaring() {
        return Config.newBuilder().addSettingsClass(SharedDirectorySettings.class);
    }
}
