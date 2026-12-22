/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.neo4j.cypher.internal.javacompat;

import static org.neo4j.kernel.impl.api.AuthorizedKernelTransactions.releaseGate;

import org.neo4j.configuration.Config;
import org.neo4j.cypher.internal.CompilerFactory;
import org.neo4j.cypher.internal.cache.CypherQueryCaches;
import org.neo4j.cypher.internal.preparser.FullyParsedQuery;
import org.neo4j.kernel.GraphDatabaseQueryService;
import org.neo4j.kernel.impl.query.QueryExecution;
import org.neo4j.kernel.impl.query.QueryExecutionKernelException;
import org.neo4j.kernel.impl.query.QueryExecutionMonitor;
import org.neo4j.kernel.impl.query.QuerySubscriber;
import org.neo4j.kernel.impl.query.TransactionalContext;
import org.neo4j.logging.InternalLogProvider;
import org.neo4j.values.virtual.MapValue;

/**
 * Each engine kind the provider can create, with every subscriber entry point bound to the statement's
 * result release gate. Bolt, the HTTP transactional endpoint and the Query API all reach Cypher here.
 */
final class ReleaseGatedEngines {
    private ReleaseGatedEngines() {}

    static final class Standard extends ExecutionEngine {
        Standard(
                GraphDatabaseQueryService queryService,
                CypherQueryCaches queryCaches,
                InternalLogProvider logProvider,
                CompilerFactory compilerFactory) {
            super(queryService, queryCaches, logProvider, compilerFactory);
        }

        @Override
        public QueryExecution executeQuery(
                String query,
                MapValue parameters,
                TransactionalContext context,
                boolean prePopulate,
                QuerySubscriber subscriber)
                throws QueryExecutionKernelException {
            return super.executeQuery(query, parameters, context, prePopulate, releaseGate(context, subscriber));
        }

        @Override
        public QueryExecution executeQuery(
                String query,
                MapValue parameters,
                TransactionalContext context,
                boolean prePopulate,
                QuerySubscriber subscriber,
                QueryExecutionMonitor monitor)
                throws QueryExecutionKernelException {
            return super.executeQuery(
                    query, parameters, context, prePopulate, releaseGate(context, subscriber), monitor);
        }

        @Override
        public QueryExecution executeQuery(
                FullyParsedQuery query,
                MapValue parameters,
                TransactionalContext context,
                boolean prePopulate,
                org.neo4j.cypher.internal.runtime.InputDataStream input,
                QueryExecutionMonitor monitor,
                QuerySubscriber subscriber)
                throws QueryExecutionKernelException {
            return super.executeQuery(
                    query, parameters, context, prePopulate, input, monitor, releaseGate(context, subscriber));
        }
    }

    static final class System extends SystemExecutionEngine {
        System(
                GraphDatabaseQueryService queryService,
                InternalLogProvider logProvider,
                CypherQueryCaches systemQueryCaches,
                CompilerFactory systemCompilerFactory,
                CypherQueryCaches normalQueryCaches,
                CompilerFactory normalCompilerFactory,
                Config config,
                boolean multiVersion) {
            super(
                    queryService,
                    logProvider,
                    systemQueryCaches,
                    systemCompilerFactory,
                    normalQueryCaches,
                    normalCompilerFactory,
                    config,
                    multiVersion);
        }

        @Override
        public QueryExecution executeQuery(
                String query,
                MapValue parameters,
                TransactionalContext context,
                boolean prePopulate,
                QuerySubscriber subscriber)
                throws QueryExecutionKernelException {
            return super.executeQuery(query, parameters, context, prePopulate, releaseGate(context, subscriber));
        }

        @Override
        public QueryExecution executeQuery(
                String query,
                MapValue parameters,
                TransactionalContext context,
                boolean prePopulate,
                QuerySubscriber subscriber,
                QueryExecutionMonitor monitor)
                throws QueryExecutionKernelException {
            return super.executeQuery(
                    query, parameters, context, prePopulate, releaseGate(context, subscriber), monitor);
        }

        @Override
        public QueryExecution executeQuery(
                FullyParsedQuery query,
                MapValue parameters,
                TransactionalContext context,
                boolean prePopulate,
                org.neo4j.cypher.internal.runtime.InputDataStream input,
                QueryExecutionMonitor monitor,
                QuerySubscriber subscriber)
                throws QueryExecutionKernelException {
            return super.executeQuery(
                    query, parameters, context, prePopulate, input, monitor, releaseGate(context, subscriber));
        }
    }

    static final class Snapshot extends SnapshotExecutionEngine {
        Snapshot(
                GraphDatabaseQueryService queryService,
                Config config,
                CypherQueryCaches queryCaches,
                InternalLogProvider logProvider,
                CompilerFactory compilerFactory) {
            super(queryService, config, queryCaches, logProvider, compilerFactory);
        }

        @Override
        public QueryExecution executeQuery(
                String query,
                MapValue parameters,
                TransactionalContext context,
                boolean prePopulate,
                QuerySubscriber subscriber)
                throws QueryExecutionKernelException {
            return super.executeQuery(query, parameters, context, prePopulate, releaseGate(context, subscriber));
        }

        @Override
        public QueryExecution executeQuery(
                String query,
                MapValue parameters,
                TransactionalContext context,
                boolean prePopulate,
                QuerySubscriber subscriber,
                QueryExecutionMonitor monitor)
                throws QueryExecutionKernelException {
            return super.executeQuery(
                    query, parameters, context, prePopulate, releaseGate(context, subscriber), monitor);
        }

        @Override
        public QueryExecution executeQuery(
                FullyParsedQuery query,
                MapValue parameters,
                TransactionalContext context,
                boolean prePopulate,
                org.neo4j.cypher.internal.runtime.InputDataStream input,
                QueryExecutionMonitor monitor,
                QuerySubscriber subscriber)
                throws QueryExecutionKernelException {
            return super.executeQuery(
                    query, parameters, context, prePopulate, input, monitor, releaseGate(context, subscriber));
        }
    }

    static final class MultiVersion extends MultiVersionExecutionEngine {
        MultiVersion(
                GraphDatabaseQueryService queryService,
                Config config,
                CypherQueryCaches queryCaches,
                InternalLogProvider logProvider,
                CompilerFactory compilerFactory) {
            super(queryService, config, queryCaches, logProvider, compilerFactory);
        }

        @Override
        public QueryExecution executeQuery(
                String query,
                MapValue parameters,
                TransactionalContext context,
                boolean prePopulate,
                QuerySubscriber subscriber)
                throws QueryExecutionKernelException {
            return super.executeQuery(query, parameters, context, prePopulate, releaseGate(context, subscriber));
        }

        @Override
        public QueryExecution executeQuery(
                String query,
                MapValue parameters,
                TransactionalContext context,
                boolean prePopulate,
                QuerySubscriber subscriber,
                QueryExecutionMonitor monitor)
                throws QueryExecutionKernelException {
            return super.executeQuery(
                    query, parameters, context, prePopulate, releaseGate(context, subscriber), monitor);
        }

        @Override
        public QueryExecution executeQuery(
                FullyParsedQuery query,
                MapValue parameters,
                TransactionalContext context,
                boolean prePopulate,
                org.neo4j.cypher.internal.runtime.InputDataStream input,
                QueryExecutionMonitor monitor,
                QuerySubscriber subscriber)
                throws QueryExecutionKernelException {
            return super.executeQuery(
                    query, parameters, context, prePopulate, input, monitor, releaseGate(context, subscriber));
        }
    }
}
