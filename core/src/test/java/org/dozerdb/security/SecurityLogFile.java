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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import org.dozerdb.test.WaitLimit;

/**
 * The security log of a test server, written to files the test reads: {@code security.log} as plain text (level
 * and message) and {@code security.json} in Neo4j's structured layout.
 */
public final class SecurityLogFile {
    private final Path directory;

    private SecurityLogFile(Path directory) {
        this.directory = directory;
    }

    /** Writes a logging configuration into {@code directory}: {@code security.log} and {@code debug.log} there. */
    public static SecurityLogFile in(Path directory) throws IOException {
        return in(directory, "INFO");
    }

    /** As {@link #in(Path)}, with the security logger at {@code level}. */
    public static SecurityLogFile in(Path directory, String level) throws IOException {
        Files.createDirectories(directory);
        Files.writeString(
                directory.resolve("logs.xml"),
                """
            <Configuration status="ERROR"><Appenders>
              <File name="Security" fileName="%s"><PatternLayout pattern="%%-5p %%m%%n"/></File>
              <File name="Json" fileName="%s"><JsonTemplateLayout
                  eventTemplateUri="classpath:org/neo4j/logging/StructuredJsonLayout.json"/></File>
              <File name="Debug" fileName="%s"><PatternLayout pattern="%%-5p %%m%%n"/></File>
            </Appenders><Loggers><Root level="INFO"><AppenderRef ref="Debug"/></Root>
              <Logger name="SecurityLogger" level="%s" additivity="false"><AppenderRef ref="Security"/>
                <AppenderRef ref="Json"/></Logger>
            </Loggers></Configuration>
            """
                        .formatted(
                                directory.resolve("security.log"),
                                directory.resolve("security.json"),
                                directory.resolve("debug.log"),
                                level));
        return new SecurityLogFile(directory);
    }

    /** The value of {@code server.logs.config}. */
    public Path configuration() {
        return directory.resolve("logs.xml");
    }

    public List<String> lines() throws IOException {
        var file = directory.resolve("security.log");
        return Files.exists(file) ? Files.readAllLines(file) : List.of();
    }

    public String text() throws IOException {
        return String.join("\n", lines());
    }

    public String debug() throws IOException {
        var file = directory.resolve("debug.log");
        return Files.exists(file) ? Files.readString(file) : "";
    }

    /** Every entry of the structured log, in the order written. */
    public List<Map<String, Object>> entries() throws IOException {
        var file = directory.resolve("security.json");
        if (!Files.exists(file)) return List.of();
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var entries = new java.util.ArrayList<Map<String, Object>>();
        for (String line : Files.readAllLines(file))
            if (!line.isBlank())
                entries.add(mapper.readValue(
                        line, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {}));
        return entries;
    }

    /**
     * The committed policy changes, in the order written: the {@code dozerdb} object of each entry (with
     * {@code eventId}, {@code policyRevision}, {@code action}, {@code actor}, {@code targets}, {@code changes},
     * {@code outcome}, {@code provider}, {@code principalId} and the correlation fields), plus the entry's
     * {@code authenticatedUser}, {@code executingUser}, {@code source} and {@code database}.
     */
    public List<Map<String, Object>> policyEvents() throws IOException {
        return extensions("dozerdb", event -> event.containsKey("changes") && !event.containsKey("durability"));
    }

    /** Privileged actions and refusals: the {@code dozerdb} object of each entry. */
    public List<Map<String, Object>> actionEvents() throws IOException {
        return extensions("dozerdb", event -> event.containsKey("resource"));
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> extensions(String name, Predicate<Map<String, Object>> wanted)
            throws IOException {
        var events = new java.util.ArrayList<Map<String, Object>>();
        for (var entry : entries())
            if (entry.get(name) instanceof Map<?, ?> extension && wanted.test((Map<String, Object>) extension)) {
                var event = new java.util.LinkedHashMap<String, Object>((Map<String, Object>) extension);
                for (String field : List.of("authenticatedUser", "executingUser", "source", "database"))
                    event.putIfAbsent(field, entry.get(field));
                events.add(event);
            }
        return events;
    }

    /** The last element; Java 17 has no {@code List.getLast()}. */
    public static <T> T last(List<T> list) {
        return list.get(list.size() - 1);
    }

    /** Waits for a line that contains every part, and returns it. */
    public String await(String... parts) throws Exception {
        return await(String.join(" + ", parts), line -> List.of(parts).stream().allMatch(line::contains));
    }

    public String await(String description, Predicate<String> matches) throws Exception {
        var found = new String[1];
        WaitLimit.until(
                "a security log line has " + description,
                () -> {
                    for (String line : lines())
                        if (matches.test(line)) {
                            found[0] = line;
                            return true;
                        }
                    return false;
                },
                () -> "no security log line with " + description + " in\n" + textOrFailure());
        return found[0];
    }

    /**
     * Waits until the privileged actions and refusals written so far, in the order written, satisfy {@code done},
     * and returns them.
     */
    public List<Map<String, Object>> awaitActions(String description, Predicate<List<Map<String, Object>>> done)
            throws Exception {
        var found = new java.util.concurrent.atomic.AtomicReference<List<Map<String, Object>>>();
        WaitLimit.until(
                "the security log entries have " + description,
                () -> {
                    var events = actionEvents();
                    found.set(events);
                    return done.test(events);
                },
                () -> "no security log entries with " + description + " in\n" + textOrFailure());
        return found.get();
    }

    /** The log's text for a failure message; a log that cannot be read is named instead of hiding the failure. */
    public String textOrFailure() {
        try {
            return text();
        } catch (Exception unreadable) {
            return "(unreadable: " + unreadable + ")";
        }
    }

    /** The lines that contain every part, once everything already handed to the logger has been written. */
    public List<String> matching(String... parts) throws IOException {
        return lines().stream()
                .filter(line -> List.of(parts).stream().allMatch(line::contains))
                .toList();
    }
}
