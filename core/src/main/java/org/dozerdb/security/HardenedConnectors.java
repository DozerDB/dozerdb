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
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.neo4j.configuration.Config;
import org.neo4j.configuration.DozerDbSettings;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.configuration.connectors.BoltConnector;
import org.neo4j.configuration.connectors.BoltConnectorInternalSettings;
import org.neo4j.configuration.connectors.HttpConnector;
import org.neo4j.configuration.helpers.SocketAddress;
import org.neo4j.configuration.ssl.SslPolicyConfig;
import org.neo4j.server.configuration.ServerSettings;

/** Validates the selected transport profile before any server connector is created. */
public final class HardenedConnectors {
    private HardenedConnectors() {}

    public static void validate(Config config) {
        validate(config, System.getenv("NEO4J_CONF"));
    }

    /**
     * @param launcherConfigurationDirectory the directory the launcher read neo4j.conf from (its NEO4J_CONF), or null
     */
    static void validate(Config config, String launcherConfigurationDirectory) {
        if (!config.get(DozerDbSettings.security_hardened)) {
            return;
        }
        require(config.get(GraphDatabaseSettings.auth_enabled), "dbms.security.auth_enabled=true");
        require(!config.get(HttpConnector.enabled), "server.http.enabled=false (use HTTPS)");
        require(!config.get(GraphDatabaseSettings.routing_enabled), "dbms.routing.enabled=false");
        // Neo4j 5.26 has one Unix socket switch, which later Neo4j versions rename to the Aura profile and replace
        // with server.bolt.unix_socket_enabled. It is a second Bolt route outside connector TLS and listen-address
        // controls. This line has no fleet discovery listener to refuse.
        require(
                !config.get(BoltConnectorInternalSettings.enable_loopback_auth),
                BoltConnectorInternalSettings.enable_loopback_auth.name() + "=false");
        require(
                config.get(BoltConnector.additional_listen_addresses).isEmpty(),
                "server.bolt.additional_listen_addresses to be empty (additional listeners are unsupported)");
        require(
                !config.get(BoltConnector.enabled)
                        || config.get(BoltConnector.encryption_level) == BoltConnector.EncryptionLevel.REQUIRED,
                "server.bolt.tls_level=REQUIRED");
        require(
                Set.of("/", "/browser.*").containsAll(config.get(ServerSettings.http_auth_allowlist)),
                "dbms.security.http_auth_allowlist to contain only / and /browser.* (or fewer paths)");
        // Early raw query entries carry query text with its passwords before parsing; Bolt protocol logging is an
        // internal diagnostic whose raw mode builds each payload's byte dump in memory (DozerDB omits message
        // contents and byte dumps from the entries it writes); protocol capture writes each connection's network
        // bytes ahead of TLS, readable when the connection is unencrypted. The profile refuses all three; the query
        // log's early raw entries are refused at runtime as well (AuditedProcedures).
        require(
                !config.get(GraphDatabaseSettings.log_queries_early_raw_logging_enabled),
                GraphDatabaseSettings.log_queries_early_raw_logging_enabled.name() + "=false");
        require(
                !config.get(BoltConnectorInternalSettings.protocol_logging),
                BoltConnectorInternalSettings.protocol_logging.name() + "=false");
        require(
                !config.get(BoltConnectorInternalSettings.protocol_capture),
                BoltConnectorInternalSettings.protocol_capture.name() + "=false");
        monitoring(config, "server.metrics.prometheus.enabled", "server.metrics.prometheus.endpoint");
        monitoring(config, "server.metrics.graphite.enabled", "server.metrics.graphite.server");
        for (var policy : config.getGroups(SslPolicyConfig.class).values()) {
            if (config.get(policy.enabled)) {
                require(!config.get(policy.trust_all), policy.trust_all.name() + "=false");
                require(!config.get(policy.trust_expired), policy.trust_expired.name() + "=false");
                require(config.get(policy.verify_hostname), policy.verify_hostname.name() + "=true");
                var versions = config.get(policy.tls_versions);
                require(
                        !versions.isEmpty() && Set.of("TLSv1.2", "TLSv1.3").containsAll(versions),
                        policy.tls_versions.name() + " to contain only TLSv1.2 and/or TLSv1.3");
            }
        }
        pluginsAndFileImport(config, launcherConfigurationDirectory);
    }

    /**
     * Plugin and file-import limits. Installed JVM code stays trusted; these checks keep the operator's trust decision
     * explicit and keep Cypher file import away from the server's own files.
     */
    private static void pluginsAndFileImport(Config config, String launcherConfigurationDirectory) {
        // An unmanaged JAX-RS extension is an HTTP route outside the tested query contract, with direct database
        // access.
        require(
                config.get(ServerSettings.third_party_packages).isEmpty(),
                "server.unmanaged_extension_classes to be empty (unmanaged HTTP extensions are unsupported)");
        for (var entry : config.get(GraphDatabaseSettings.procedure_unrestricted)) {
            var namespace = entry.split("\\.", -1)[0];
            require(
                    !namespace.isEmpty() && !namespace.contains("*"),
                    GraphDatabaseSettings.procedure_unrestricted.name()
                            + " entries to begin with a literal namespace such as apoc.*; '" + entry
                            + "' would give unrelated installed plugins unrestricted access");
        }
        if (config.get(GraphDatabaseSettings.allow_file_urls)) {
            var requirement = GraphDatabaseSettings.load_csv_file_url_root.name()
                    + " to name a directory that is not, contains none of and is not inside the data, transaction-log,"
                    + " logs, configuration, plugin, dumps, script, metrics or certificate directories or a private"
                    + " key's directory, and does not contain the home directory, or "
                    + GraphDatabaseSettings.allow_file_urls.name() + "=false";
            require(config.isExplicitlySet(GraphDatabaseSettings.load_csv_file_url_root), requirement);
            var root = realPath(config.get(GraphDatabaseSettings.load_csv_file_url_root), requirement);
            var home = realPath(config.get(GraphDatabaseSettings.neo4j_home), requirement);
            require(!home.startsWith(root), requirement);
            for (var directory : serverDirectories(config, launcherConfigurationDirectory)) {
                var server = realPath(directory, requirement);
                require(!server.startsWith(root) && !root.startsWith(server), requirement);
            }
        }
    }

    /** Directories holding store files, dumps, scripts, logs, metrics, configuration, plugin code or key material. */
    private static List<Path> serverDirectories(Config config, String launcherConfigurationDirectory) {
        var directories = new ArrayList<>(List.of(
                config.get(GraphDatabaseSettings.data_directory),
                config.get(GraphDatabaseSettings.transaction_logs_root_path),
                config.get(GraphDatabaseSettings.database_dumps_root_path),
                config.get(GraphDatabaseSettings.script_root_path),
                config.get(GraphDatabaseSettings.logs_directory),
                config.get(GraphDatabaseSettings.plugin_dir),
                config.get(GraphDatabaseSettings.neo4j_home).resolve("certificates")));
        directories.addAll(configurationDirectories(config, launcherConfigurationDirectory));
        // Metrics is an optional module; its directory setting exists only when the module is installed.
        var metrics = config.getDeclaredSettings().get("server.directories.metrics");
        if (metrics != null && config.get(metrics) instanceof Path directory) {
            directories.add(directory);
        }
        // Every configured policy, enabled or not, names key material on disk.
        for (var policy : config.getGroups(SslPolicyConfig.class).values()) {
            directories.add(config.get(policy.base_directory));
            var key = config.get(policy.private_key);
            if (key != null && key.getParent() != null) {
                directories.add(key.getParent());
            }
        }
        return directories;
    }

    /**
     * Neo4j 5.26 has no configuration-directory setting. The launcher reads neo4j.conf from the directory named by
     * NEO4J_CONF, which the server process inherits, or from conf in the installation directory; the logging
     * configuration files have their own settings.
     */
    private static List<Path> configurationDirectories(Config config, String launcher) {
        var directories = new ArrayList<Path>();
        directories.add(config.get(GraphDatabaseSettings.neo4j_home).resolve(Config.DEFAULT_CONFIG_DIR_NAME));
        if (launcher != null && !launcher.isBlank()) {
            directories.add(Path.of(launcher));
        }
        for (var file : List.of(
                config.get(GraphDatabaseSettings.server_logging_config_path),
                config.get(GraphDatabaseSettings.user_logging_config_path))) {
            if (file != null && file.getParent() != null) {
                directories.add(file.getParent());
            }
        }
        return directories;
    }

    /**
     * The real path of the deepest existing ancestor, followed by the rest of the path. A symbolic link anywhere in an
     * existing prefix is resolved; a link that cannot be resolved is refused rather than compared by name.
     */
    static Path realPath(Path path, String requirement) {
        var absolute = path.toAbsolutePath().normalize();
        var existing = absolute;
        while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
            existing = existing.getParent();
        }
        if (existing == null) {
            return absolute;
        }
        try {
            return existing.toRealPath().resolve(existing.relativize(absolute));
        } catch (IOException unresolved) {
            throw refusal(requirement + " (" + absolute + " cannot be resolved)", unresolved);
        }
    }

    private static void monitoring(Config config, String enabledName, String addressName) {
        // Metrics is an optional module. Inspect its declared settings without creating a core-to-metrics dependency.
        var enabled = config.getDeclaredSettings().get(enabledName);
        if (enabled != null && Boolean.TRUE.equals(config.get(enabled))) {
            var address = (SocketAddress) config.get(config.getSetting(addressName));
            require(
                    Set.of("127.0.0.1", "::1").contains(address.getHostname()),
                    addressName
                            + " to use a literal loopback address; this monitoring transport has no TLS/authentication");
        }
    }

    private static void require(boolean allowed, String requirement) {
        if (!allowed) {
            throw refusal(requirement, null);
        }
    }

    private static IllegalArgumentException refusal(String requirement, Throwable cause) {
        return new IllegalArgumentException("dbms.security.hardened requires " + requirement, cause);
    }
}
