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

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.neo4j.configuration.Config;
import org.neo4j.configuration.DozerDbSettings;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.configuration.connectors.BoltConnector;
import org.neo4j.configuration.connectors.HttpConnector;
import org.neo4j.configuration.connectors.HttpsConnector;
import org.neo4j.configuration.helpers.SocketAddress;
import org.neo4j.configuration.ssl.SslPolicyConfig;
import org.neo4j.configuration.ssl.SslPolicyScope;
import org.neo4j.graphdb.config.Setting;
import org.neo4j.harness.DozerDbBuilders;
import org.neo4j.harness.Neo4jBuilder;
import org.neo4j.server.configuration.ServerSettings;

class HardenedConnectorsIntegrationTest {

    private static Neo4jBuilder hardenedBuilder() {
        return DozerDbBuilders.newInProcessBuilder()
                .withConfig(HttpConnector.enabled, false)
                .withConfig(HttpsConnector.enabled, false)
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(DozerDbSettings.security_hardened, true)
                .withConfig(GraphDatabaseSettings.routing_enabled, false)
                .withConfig(BoltConnector.enabled, false);
    }

    @Test
    void refusesAdditionalBoltListeners() {
        assertThatThrownBy(() -> {
                    try (var server = hardenedBuilder()
                            .withConfig(
                                    BoltConnector.additional_listen_addresses,
                                    Set.of(new SocketAddress("127.0.0.1", 0)))
                            .build()) {}
                })
                .hasStackTraceContaining("hardened requires server.bolt.additional_listen_addresses to be empty");
    }

    @ParameterizedTest
    @CsvSource({
        "server.http.enabled,true,server.http.enabled=false",
        "server.bolt.enabled,true,server.bolt.tls_level=REQUIRED",
        "dbms.routing.enabled,true,dbms.routing.enabled=false",
        // The Unix socket of this line: a second Bolt route outside connector TLS and listen-address controls.
        "internal.dbms.loopback_enabled,true,internal.dbms.loopback_enabled=false",
        // Raw query text and raw Bolt traffic carry passwords and tokens before any obfuscation.
        "db.logs.query.early_raw_logging_enabled,true,db.logs.query.early_raw_logging_enabled=false",
        "internal.server.bolt.protocol_logging,true,internal.server.bolt.protocol_logging=false",
        "internal.server.bolt.protocol_capture,true,internal.server.bolt.protocol_capture=false"
    })
    void refusesInsecureConnectorCombinations(String setting, String value, String diagnostic) throws Exception {
        assertThatThrownBy(() -> {
                    try (var server = hardenedBuilder()
                            .withConfig(
                                    (Setting<Boolean>)
                                            (Setting<?>) Config.defaults().getSetting(setting),
                                    Boolean.valueOf(value))
                            .build()) {}
                })
                .hasStackTraceContaining(diagnostic);
    }

    @ParameterizedTest
    @CsvSource({"trust_all,true", "trust_expired,true", "verify_hostname,false"})
    void refusesPermissiveTlsPolicyBeforeReadingCertificates(String name, boolean value) {
        var policy = SslPolicyConfig.forScope(SslPolicyScope.BOLT);
        var setting =
                switch (name) {
                    case "trust_all" -> policy.trust_all;
                    case "trust_expired" -> policy.trust_expired;
                    default -> policy.verify_hostname;
                };
        assertThatThrownBy(() -> {
                    try (var server = hardenedBuilder()
                            .withConfig(policy.enabled, true)
                            .withConfig(policy.trust_expired, false)
                            .withConfig(setting, value)
                            .build()) {}
                })
                .hasStackTraceContaining("hardened requires " + setting.name());
    }

    @Test
    void refusesQueryAuthenticationAllowlistBypass() {
        assertThatThrownBy(() -> {
                    try (var server = hardenedBuilder()
                            .withConfig(ServerSettings.http_auth_allowlist, List.of("/.*"))
                            .build()) {}
                })
                .hasStackTraceContaining("hardened requires dbms.security.http_auth_allowlist");
    }

    @Test
    void refusesObsoleteTlsProtocols() {
        var policy = SslPolicyConfig.forScope(SslPolicyScope.BOLT);
        assertThatThrownBy(() -> {
                    try (var server = hardenedBuilder()
                            .withConfig(policy.enabled, true)
                            .withConfig(policy.trust_expired, false)
                            // Off by default on this line.
                            .withConfig(policy.verify_hostname, true)
                            .withConfig(policy.tls_versions, List.of("TLSv1"))
                            .build()) {}
                })
                .hasStackTraceContaining("hardened requires " + policy.tls_versions.name());
    }

    @Test
    void hardenedServerRefusesAuthenticationDisabledBeforeOpeningConnectors() {
        assertThatThrownBy(() -> {
                    try (var server = DozerDbBuilders.newInProcessBuilder()
                            .withDisabledServer()
                            .withConfig(BoltConnector.enabled, false)
                            .withConfig(DozerDbSettings.security_hardened, true)
                            .withConfig(GraphDatabaseSettings.auth_enabled, false)
                            .build()) {}
                })
                .hasStackTraceContaining("dbms.security.auth_enabled=true");
    }

    @Test
    void startsWithAConfinedImportRootAndNamespacedUnrestrictedPlugins(@TempDir Path imports) {
        try (var server = hardenedBuilder()
                .withConfig(GraphDatabaseSettings.load_csv_file_url_root, imports)
                .withConfig(GraphDatabaseSettings.procedure_unrestricted, List.of("apoc.*", "gds.*"))
                .build()) {
            assertNotNull(server.defaultDatabaseService());
        }
        // Without file URLs there is no file import to confine.
        try (var server = hardenedBuilder()
                .withConfig(GraphDatabaseSettings.allow_file_urls, false)
                .build()) {
            assertNotNull(server.defaultDatabaseService());
        }
    }

    @Test
    void refusesFileImportWithoutAConfinedRoot() {
        // Upstream reads any file the server process can read when no import root is set.
        assertThatThrownBy(() -> {
                    try (var server = hardenedBuilder().build()) {}
                })
                .hasStackTraceContaining("hardened requires server.directories.import");
        // A root that contains the installation, data, plugin or certificate directories confines nothing.
        assertThatThrownBy(() -> {
                    try (var server = hardenedBuilder()
                            .withConfig(GraphDatabaseSettings.load_csv_file_url_root, Path.of("/"))
                            .build()) {}
                })
                .hasStackTraceContaining("hardened requires server.directories.import");
    }

    /**
     * An import root may neither be, contain nor sit inside a directory holding the server's own files, compared by
     * real path so that a symbolic link cannot point the root back into one of them.
     */
    @ParameterizedTest(name = "{0}")
    @ValueSource(
            strings = {
                "data",
                "data/databases",
                "transactions/neo4j",
                "logs",
                "conf",
                "plugins/lib",
                "certificates",
                "certificates/bolt/trusted",
                "keys",
                "dumps",
                "dumps/neo4j",
                "scripts",
                "link-to-data",
                "link-to-conf/sub"
            })
    void refusesAnImportRootThatOverlapsTheServersOwnFiles(String root, @TempDir Path base) throws IOException {
        Files.createDirectories(base.resolve("data/databases"));
        Files.createDirectories(base.resolve("conf"));
        Files.createSymbolicLink(base.resolve("link-to-data"), base.resolve("data"));
        Files.createSymbolicLink(base.resolve("link-to-conf"), base.resolve("conf"));
        assertRefusedImportRoot(base, base.resolve(root));
    }

    @Test
    void refusesAnImportRootContainingTheServersOwnFiles(@TempDir Path base) throws IOException {
        assertRefusedImportRoot(base, base);
    }

    /** Starts a hardened server whose own directories all sit in {@code base}, with the given import root. */
    private static void assertRefusedImportRoot(Path base, Path importRoot) throws IOException {
        var bolt = SslPolicyConfig.forScope(SslPolicyScope.BOLT);
        // The logging configuration is read before the profile is checked, so the file has to exist.
        Files.createDirectories(base.resolve("conf"));
        Files.writeString(
                base.resolve("conf/server-logs.xml"),
                "<Configuration><Appenders/><Loggers><Root level=\"INFO\"/></Loggers></Configuration>");
        assertThatThrownBy(() -> {
                    try (var server = hardenedBuilder()
                            .withConfig(GraphDatabaseSettings.data_directory, base.resolve("data"))
                            .withConfig(GraphDatabaseSettings.transaction_logs_root_path, base.resolve("transactions"))
                            .withConfig(GraphDatabaseSettings.logs_directory, base.resolve("logs"))
                            // This line has no configuration-directory setting: the directory of the logging
                            // configuration stands for a configuration directory outside the installation.
                            .withConfig(
                                    GraphDatabaseSettings.server_logging_config_path,
                                    base.resolve("conf/server-logs.xml"))
                            .withConfig(GraphDatabaseSettings.plugin_dir, base.resolve("plugins"))
                            // Both default to inside the data directory but can be moved; dumps hold whole stores.
                            .withConfig(GraphDatabaseSettings.database_dumps_root_path, base.resolve("dumps"))
                            .withConfig(GraphDatabaseSettings.script_root_path, base.resolve("scripts"))
                            // A configured policy that is not enabled still names key material on disk.
                            .withConfig(bolt.base_directory, base.resolve("certificates/bolt"))
                            .withConfig(bolt.private_key, base.resolve("keys/private.key"))
                            .withConfig(GraphDatabaseSettings.load_csv_file_url_root, importRoot)
                            .build()) {}
                })
                .hasStackTraceContaining("hardened requires server.directories.import");
    }

    @Test
    void startsWithAnImportRootBesideTheServersOwnFiles(@TempDir Path base) throws IOException {
        Files.createDirectories(base.resolve("data"));
        Files.createDirectories(base.resolve("import"));
        try (var server = hardenedBuilder()
                .withConfig(GraphDatabaseSettings.data_directory, base.resolve("data"))
                .withConfig(GraphDatabaseSettings.load_csv_file_url_root, base.resolve("import"))
                .build()) {
            assertNotNull(server.defaultDatabaseService());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"*", "*.load", "ap*.load", "*apoc.load"})
    void refusesUnrestrictedEntriesWithoutALiteralNamespace(String entry, @TempDir Path imports) {
        assertThatThrownBy(() -> {
                    try (var server = hardenedBuilder()
                            .withConfig(GraphDatabaseSettings.load_csv_file_url_root, imports)
                            .withConfig(GraphDatabaseSettings.procedure_unrestricted, List.of("apoc.*", entry))
                            .build()) {}
                })
                .hasStackTraceContaining("hardened requires dbms.security.procedures.unrestricted");
    }

    @Test
    void refusesUnmanagedHttpExtensions(@TempDir Path imports) {
        assertThatThrownBy(() -> {
                    try (var server = hardenedBuilder()
                            .withConfig(GraphDatabaseSettings.load_csv_file_url_root, imports)
                            .withUnmanagedExtension("/probe", HardenedConnectorsIntegrationTest.class)
                            .build()) {}
                })
                .hasStackTraceContaining("hardened requires server.unmanaged_extension_classes to be empty");
    }

    /**
     * The directory the launcher read neo4j.conf from (NEO4J_CONF) is one of the server's own directories, so an import
     * root inside it is refused. The same root is accepted when the launcher named no such directory.
     */
    @Test
    void refusesAnImportRootInsideTheLaunchersConfigurationDirectory(@TempDir Path base) throws IOException {
        var launcher = Files.createDirectories(base.resolve("launcher-conf"));
        var importRoot = Files.createDirectories(launcher.resolve("import"));
        var config = Config.newBuilder()
                .set(DozerDbSettings.security_hardened, true)
                .set(GraphDatabaseSettings.auth_enabled, true)
                .set(HttpConnector.enabled, false)
                .set(GraphDatabaseSettings.routing_enabled, false)
                .set(BoltConnector.enabled, false)
                .set(GraphDatabaseSettings.neo4j_home, base.resolve("home"))
                .set(GraphDatabaseSettings.load_csv_file_url_root, importRoot)
                .build();
        HardenedConnectors.validate(config, null);
        assertThatThrownBy(() -> HardenedConnectors.validate(config, launcher.toString()))
                .hasMessageContaining("hardened requires server.directories.import");
    }
}
