/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.neo4j.harness.internal;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.apache.commons.lang3.SystemUtils;
import org.dozerdb.test.StallDump;
import org.neo4j.configuration.Config;
import org.neo4j.configuration.DozerDbSettings;
import org.neo4j.configuration.connectors.BoltConnector;
import org.neo4j.configuration.connectors.HttpsConnector;
import org.neo4j.configuration.ssl.SslPolicyConfig;
import org.neo4j.configuration.ssl.SslPolicyScope;
import org.neo4j.dbms.api.DatabaseManagementService;
import org.neo4j.graphdb.facade.DatabaseManagementServiceFactory;
import org.neo4j.graphdb.facade.ExternalDependencies;

/**
 * An in-process Neo4j builder that bootstraps the DozerDb edition module,
 * enabling enterprise features (constraints, multi-database, etc.) in test
 * harness mode without requiring a running server.
 *
 * <p>Mirrors {@code InProcessNeo4jBuilder} but swaps {@code CommunityEditionModule}
 * for {@code DozerDbEditionModule} and uses {@code DbmsInfo.ENTERPRISE}.</p>
 */
public class DozerDbInProcessNeo4jBuilder extends AbstractInProcessNeo4jBuilder {

    /**
     * Creates a builder using the standard Java temp directory as the working directory.
     */
    public DozerDbInProcessNeo4jBuilder() {
        this(SystemUtils.getJavaIoTmpDir().toPath());
    }

    /**
     * Creates a builder using the specified directory as the working directory.
     *
     * @param workingDir the directory where temporary Neo4j data will be stored
     */
    public DozerDbInProcessNeo4jBuilder(final Path workingDir) {
        withWorkingDir(workingDir);
        // DozerDB enables the internal routing listener that the Community harness omits.
        // Keep simultaneous real-server tests isolated just like the public Bolt listener.
        withConfig(
                org.neo4j.configuration.GraphDatabaseSettings.routing_listen_address,
                new org.neo4j.configuration.helpers.SocketAddress("localhost", 0));
        // Neo4j waits a five-second quiet period for each Bolt event loop group at shutdown; a test server has no
        // client left to drain.
        withConfig(
                org.neo4j.configuration.GraphDatabaseInternalSettings.netty_server_shutdown_quiet_period,
                java.time.Duration.ZERO);
    }

    /**
     * Creates the {@link DatabaseManagementService} using the DozerDb enterprise edition module.
     *
     * @param config       the Neo4j configuration
     * @param dependencies external dependencies for the database
     * @return a fully initialized {@link DatabaseManagementService} with enterprise capabilities
     */
    @Override
    protected DatabaseManagementService createNeo(final Config config, final ExternalDependencies dependencies) {
        keepHardenedTlsPolicies(config);
        final DatabaseManagementServiceFactory facadeFactory =
                new org.dozerdb.security.DozerDbManagementServiceFactory();
        return watchedShutdown(facadeFactory.build(config, false, dependencies));
    }

    /**
     * The same service, with its shutdown watched: a shutdown still running at the tests' wait limit is dumped
     * thread by thread and fails once it returns ({@link StallDump}), so a server that stalls while stopping is
     * reported with the evidence instead of only making its test slow. Nothing else about the service changes.
     */
    private static DatabaseManagementService watchedShutdown(final DatabaseManagementService service) {
        return (DatabaseManagementService) Proxy.newProxyInstance(
                DatabaseManagementService.class.getClassLoader(),
                new Class<?>[] {DatabaseManagementService.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("shutdown") && method.getParameterCount() == 0) {
                        StallDump.watch("server shutdown", service::shutdown);
                        return null;
                    }
                    try {
                        return method.invoke(service, arguments);
                    } catch (InvocationTargetException thrown) {
                        throw thrown.getCause();
                    }
                });
    }

    /**
     * The Neo4j harness makes every TLS policy trust all certificates whenever a TLS connector is on, which the
     * hardened profile refuses. A hardened server keeps the harness's certificate and trusts only its trusted
     * directory. This also overrides a test's own {@code trust_all=true} on a hardened server with a TLS connector,
     * so a test that expects the profile to refuse {@code trust_all} must keep every client connector off.
     */
    private static void keepHardenedTlsPolicies(final Config config) {
        final boolean tlsConnector = config.get(HttpsConnector.enabled)
                || config.get(BoltConnector.enabled)
                        && config.get(BoltConnector.encryption_level) != BoltConnector.EncryptionLevel.DISABLED;
        if (!tlsConnector || !config.get(DozerDbSettings.security_hardened)) {
            return;
        }
        for (var scope : List.of(SslPolicyScope.HTTPS, SslPolicyScope.BOLT)) {
            final var policy = SslPolicyConfig.forScope(scope);
            config.set(policy.trust_all, false);
            try {
                Files.createDirectories(config.get(policy.trusted_dir));
                Files.createDirectories(config.get(policy.revoked_dir));
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }
    }
}
