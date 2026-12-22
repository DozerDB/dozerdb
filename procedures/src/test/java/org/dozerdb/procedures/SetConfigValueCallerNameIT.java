/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.dozerdb.procedures;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.dozerdb.security.OperatorText;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.internal.kernel.api.connectioninfo.ClientConnectionInfo;
import org.neo4j.internal.kernel.api.security.AccessMode;
import org.neo4j.internal.kernel.api.security.AuthSubject;
import org.neo4j.internal.kernel.api.security.AuthenticationResult;
import org.neo4j.internal.kernel.api.security.SecurityContext;
import org.neo4j.kernel.api.KernelTransaction;
import org.neo4j.kernel.internal.GraphDatabaseAPI;

/**
 * The debug log names the user who changed a setting. A name an identity provider supplied may hold a character
 * that changes how a line reads (a C1 control, the line or paragraph separator, a bidirectional control); the line
 * shows it escaped, as the security log and the query log do. Native user names cannot hold such characters and the
 * identity provider fixture is not on this module's test classpath, so the caller here is a kernel login context
 * that carries the name, on a real server that runs the real procedure.
 */
class SetConfigValueCallerNameIT {
    private static final int[] LINE_CHANGING = {
        0x7F, 0x80, 0x85, 0x9F, 0x2028, 0x2029, 0x061C, 0x200E, 0x200F, 0x202A, 0x202E, 0x2066, 0x2069
    };

    @Test
    void aCallerNameWithLineChangingCharactersIsWrittenEscapedInTheDebugLog(@TempDir Path home) throws Exception {
        var debug = home.resolve("debug.log");
        var xml = home.resolve("logs.xml");
        Files.writeString(
                xml,
                """
            <Configuration status="ERROR"><Appenders>
            <File name="Debug" fileName="%s"><PatternLayout pattern="%%-5p %%m%%n"/></File>
            </Appenders><Loggers><Root level="DEBUG"><AppenderRef ref="Debug"/></Root></Loggers></Configuration>
            """
                        .formatted(debug));
        try (var server = ProcedureServers.start(
                builder -> builder.withConfig(GraphDatabaseSettings.data_directory, home.resolve("data"))
                        .withConfig(GraphDatabaseSettings.server_logging_config_path, xml))) {
            var database = (GraphDatabaseAPI) server.defaultDatabaseService();
            for (int code : LINE_CHANGING) {
                try (var tx = database.beginTransaction(
                        KernelTransaction.Type.EXPLICIT, caller("ali" + (char) code + "ce"))) {
                    tx.execute(
                                    "CALL dbms.setConfigValue('db.logs.query.threshold', $value)",
                                    Map.of("value", code + "ms"))
                            .close();
                    tx.commit();
                }
            }
        }
        String output = Files.readString(debug);
        for (int code : LINE_CHANGING) {
            String named = String.format("U+%04X", code);
            assertTrue(OperatorText.changesLine(code), named);
            assertEquals(-1, output.indexOf(code), "debug.log holds " + named);
            String escaped = String.format("called by user 'ali\\u%04xce'", code);
            assertTrue(
                    output.lines()
                            .anyMatch(line ->
                                    line.contains("db.logs.query.threshold changed to ") && line.contains(escaped)),
                    "the change by the name with " + named + " reads " + escaped + ":\n" + output);
        }
    }

    /** A caller with full access whose user name is {@code name}, as a login leaves it in a transaction. */
    private static SecurityContext caller(String name) {
        var subject = new AuthSubject() {
            @Override
            public AuthenticationResult getAuthenticationResult() {
                return AuthenticationResult.SUCCESS;
            }

            @Override
            public boolean hasUsername(String username) {
                return name.equals(username);
            }

            @Override
            public String executingUser() {
                return name;
            }
        };
        return new SecurityContext(subject, AccessMode.Static.FULL, ClientConnectionInfo.EMBEDDED_CONNECTION, null);
    }
}
