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
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.harness.DozerDbBuilders;
import org.neo4j.procedure.Procedure;

/**
 * Neo4j 2026.11.0 rewrote {@code ProcedureClassLoader}: it resolves the classes of each jar in {@code plugins/} per
 * jar, where 2026.10.2 kept one entry per class name. A procedure class that two jars both contain (a plugin
 * installed twice in two versions, or a library copied into two plugin jars) is therefore compiled once per jar,
 * and the second registration fails: the server does not start, naming the procedure. DozerDB loads plugins through
 * the same Neo4j code, so it is expected to behave as Neo4j Community 2026.11.0
 * does; 2026.10.2, and so DozerDB 1.2.1, started and registered the procedure once. One jar alone starts and answers.
 */
class PluginJarsSharingAClassIntegrationTest {
    /** A plugin procedure that both jars contain. */
    public static final class Shared {
        @Procedure(name = "plugin.shared")
        public Stream<Answer> shared() {
            return Stream.of(new Answer(42));
        }
    }

    public static final class Answer {
        public long value;

        public Answer(long value) {
            this.value = value;
        }
    }

    @TempDir
    Path plugins;

    @Test
    void oneJarWithTheProcedureStartsAndAnswers() throws IOException {
        jar(plugins.resolve("first.jar"), Shared.class, Answer.class);
        try (var server = start();
                var driver = GraphDatabase.driver(server.boltURI(), AuthTokens.none());
                var session = driver.session(SessionConfig.forDatabase("neo4j"))) {
            assertEquals(
                    42,
                    session.run("CALL plugin.shared()").single().get("value").asLong());
        }
    }

    @Test
    void aProcedureClassInTwoPluginJarsStopsTheStartNamingTheProcedure() throws IOException {
        jar(plugins.resolve("first.jar"), Shared.class, Answer.class);
        jar(plugins.resolve("second.jar"), Shared.class, Answer.class);
        var refused = assertThrows(RuntimeException.class, () -> start().close());
        Throwable cause = refused;
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }
        assertEquals(
                "Unable to register procedure, because the name `plugin.shared` is already in use.",
                cause.getMessage());
    }

    private org.neo4j.harness.Neo4j start() {
        return DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, false)
                .withConfig(GraphDatabaseSettings.plugin_dir, plugins)
                .build();
    }

    private static void jar(Path artifact, Class<?>... classes) throws IOException {
        Files.createDirectories(artifact.getParent());
        try (var jar = new JarOutputStream(Files.newOutputStream(artifact))) {
            for (var type : classes) {
                var entry = type.getName().replace('.', '/') + ".class";
                try (var bytes = type.getClassLoader().getResourceAsStream(entry)) {
                    jar.putNextEntry(new JarEntry(entry));
                    jar.write(bytes.readAllBytes());
                    jar.closeEntry();
                }
            }
        }
    }
}
