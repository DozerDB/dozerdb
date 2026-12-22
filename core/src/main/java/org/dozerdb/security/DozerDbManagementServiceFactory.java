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

import org.neo4j.collection.Dependencies;
import org.neo4j.configuration.Config;
import org.neo4j.graphdb.facade.DatabaseManagementServiceFactory;
import org.neo4j.graphdb.facade.ExternalDependencies;
import org.neo4j.graphdb.facade.GraphDatabaseDependencies;
import org.neo4j.graphdb.factory.module.GlobalModule;
import org.neo4j.graphdb.factory.module.edition.DozerDbEditionModule;
import org.neo4j.kernel.impl.factory.DbmsInfo;
import org.neo4j.logging.InternalLogProvider;
import org.neo4j.logging.internal.LogService;

/** Installs the same safe diagnostic boundary for packaged and embedded DozerDB startup. */
public final class DozerDbManagementServiceFactory extends DatabaseManagementServiceFactory {
    static {
        // Embedded startup must install before upstream GlobalModule can resolve wildcard-classpath copies.
        org.neo4j.kernel.impl.api.KernelLifecycleBootstrap.install();
    }

    public DozerDbManagementServiceFactory() {
        super(DbmsInfo.ENTERPRISE, DozerDbEditionModule::new);
    }

    @Override
    protected GlobalModule createGlobalModule(Config config, boolean daemonMode, ExternalDependencies dependencies) {
        var resolver = dependencies.dependencies();
        if (config.get(org.neo4j.configuration.GraphDatabaseSettings.auth_enabled)) {
            var guarded = resolver == null ? new Dependencies() : new Dependencies(resolver);
            guarded.satisfyDependency(AuditedProcedures.create());
            dependencies =
                    GraphDatabaseDependencies.newDependencies(dependencies).dependencies(guarded);
            resolver = guarded;
        }
        if (resolver != null && resolver.containsDependency(LogService.class)) {
            var guarded = new Dependencies(resolver);
            guarded.satisfyDependency(SafeDiagnosticLogs.wrap(resolver.resolveDependency(LogService.class)));
            dependencies =
                    GraphDatabaseDependencies.newDependencies(dependencies).dependencies(guarded);
        }
        // Trusted embedding/test dependency, not a procedure component or remote configuration control.
        var clock = resolver != null && resolver.containsDependency(org.neo4j.time.SystemNanoClock.class)
                ? resolver.resolveDependency(org.neo4j.time.SystemNanoClock.class)
                : null;
        return new GlobalModule(config, DbmsInfo.ENTERPRISE, daemonMode, dependencies) {
            @Override
            protected org.neo4j.time.SystemNanoClock createClock() {
                return clock == null ? super.createClock() : clock;
            }

            @Override
            protected LogService createLogService(InternalLogProvider user, boolean daemon) {
                return SafeDiagnosticLogs.wrap(super.createLogService(user, daemon));
            }
        };
    }
}
