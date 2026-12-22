/*
 * Copyright (c) "Neo4j"
 * Neo4j Sweden AB [http://neo4j.com]
 *
 * This file is part of Neo4j.
 *
 * Neo4j is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

/*
 *  Modifications Copyright (c) DozerDB
 *  https://dozerdb.org
 */

package org.neo4j.graphdb.factory.module.edition;

import static org.neo4j.configuration.GraphDatabaseSettings.SYSTEM_DATABASE_NAME;
import static org.neo4j.configuration.GraphDatabaseSettings.initial_default_database;
import static org.neo4j.dbms.database.DatabaseContextProviderDelegate.delegate;
import static org.neo4j.dbms.routing.RoutingTableTTLProvider.ttlFromConfig;

import java.util.Set;
import org.neo4j.bolt.dbapi.BoltGraphDatabaseManagementServiceSPI;
import org.neo4j.bolt.tx.TransactionManager;
import org.neo4j.collection.Dependencies;
import org.neo4j.configuration.Config;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.dbms.CommunityDatabaseStateService;
import org.neo4j.dbms.CommunityKernelPanicListener;
import org.neo4j.dbms.DatabaseStateService;
import org.neo4j.dbms.api.DatabaseManagementService;
import org.neo4j.dbms.database.*;
import org.neo4j.dbms.database.readonly.ReadOnlyChangeListener;
import org.neo4j.dbms.database.readonly.ReadOnlyDatabases;
import org.neo4j.dbms.database.readonly.SystemGraphReadOnlyDatabaseLookupFactory;
import org.neo4j.dbms.database.readonly.SystemGraphReadOnlyListener;
import org.neo4j.dbms.identity.DefaultIdentityModule;
import org.neo4j.dbms.identity.ServerIdentity;
import org.neo4j.dbms.identity.ServerIdentityFactory;
import org.neo4j.dbms.routing.*;
import org.neo4j.dbms.systemgraph.CommunityTopologyGraphComponent;
import org.neo4j.dbms.systemgraph.SystemDatabaseProvider;
import org.neo4j.graphdb.factory.module.GlobalModule;
import org.neo4j.io.device.DeviceMapper;
import org.neo4j.kernel.api.security.SecurityModule;
import org.neo4j.kernel.api.security.provider.NoAuthSecurityProvider;
import org.neo4j.kernel.api.security.provider.SecurityProvider;
import org.neo4j.kernel.database.*;
import org.neo4j.kernel.impl.api.TransactionalProcessFactory;
import org.neo4j.kernel.impl.factory.DbmsInfo;
import org.neo4j.kernel.impl.factory.DefaultTransactionalProcessFactory;
import org.neo4j.kernel.impl.pagecache.CommunityIOControllerService;
import org.neo4j.kernel.lifecycle.Lifecycle;
import org.neo4j.kernel.lifecycle.LifecycleAdapter;
import org.neo4j.logging.InternalLogProvider;
import org.neo4j.logging.internal.LogService;
import org.neo4j.procedure.impl.ProcedureConfig;
import org.neo4j.router.CommunityQueryRouterBootstrap;
import org.neo4j.server.CommunityNeoWebServer;
import org.neo4j.server.config.AuthConfigProvider;
import org.neo4j.server.security.auth.CommunitySecurityModule;
import org.neo4j.server.security.systemgraph.CommunityDefaultDatabaseResolver;
import org.neo4j.ssl.config.SslPolicyLoader;

/**
 * This class extends the CommunityEditionModule code adding in the appropriate hooks to enable DozerDb additional features such as multi database.
 */
public class DozerDbEditionModule extends AbstractEditionModule implements DefaultDatabaseContextFactoryComponents {
    protected final SslPolicyLoader sslPolicyLoader;
    protected final GlobalModule globalModule;
    protected final ServerIdentity identityModule;
    private final MapCachingDatabaseReferenceRepository databaseReferenceRepo;
    private final DeviceMapper deviceMapper;
    private final InternalLogProvider logProvider;
    private final org.dozerdb.security.ProviderSecurityLog securityLog;
    private final org.dozerdb.security.NativePolicy nativePolicy;
    protected DatabaseStateService databaseStateService;
    private Lifecycle defaultDatabaseInitializer = new LifecycleAdapter();
    private SystemGraphComponents systemGraphComponents;

    /**
     * Constructs the DozerDB edition module, initializing SSL, identity, device mapping,
     * connection tracking, and security logging infrastructure.
     *
     * @param globalModule the global module providing shared infrastructure
     */
    public DozerDbEditionModule(GlobalModule globalModule) {
        var hooks = org.dozerdb.security.KernelLifecycleIntegrity.verify();
        globalModule
                .getLogService()
                .getInternalLogProvider()
                .getLog(DozerDbEditionModule.class)
                .info(
                        "DozerDB lifecycle hooks verified: origin=%s loader=%s classes=%d manifestSHA256=%s",
                        hooks.origin(), hooks.loader(), hooks.classes(), hooks.manifestSha256());
        Dependencies globalDependencies = globalModule.getGlobalDependencies();
        var embedding = globalModule.getExternalDependencyResolver();
        var lifecycle = embedding.containsDependency(org.dozerdb.security.AuthorizationLifecycle.class)
                ? embedding.resolveDependency(org.dozerdb.security.AuthorizationLifecycle.class)
                : org.dozerdb.security.AuthorizationLifecycle.NONE;
        globalDependencies.satisfyDependency(lifecycle);
        nativePolicy = new org.dozerdb.security.NativePolicy(lifecycle);
        globalDependencies.satisfyDependency(
                embedding.containsDependency(org.neo4j.dbms.database.DatabaseStoreInstrumentation.class)
                        ? embedding.resolveDependency(org.neo4j.dbms.database.DatabaseStoreInstrumentation.class)
                        : org.neo4j.dbms.database.DatabaseStoreInstrumentation.NONE);
        Config globalConfig = globalModule.getGlobalConfig();
        org.dozerdb.security.HardenedConnectors.validate(globalConfig);
        LogService logService = globalModule.getLogService();
        org.dozerdb.security.UnsupportedSecuritySettings.validate(
                globalConfig, logService.getInternalLogProvider().getLog(DozerDbEditionModule.class));
        // Before the usage reporter and the web server start, which read these settings then.
        org.dozerdb.security.TelemetryDefaults.apply(globalConfig, logService.getUserLog(DozerDbEditionModule.class));
        org.dozerdb.security.HardenedImports.applyBlocklistDefault(
                globalConfig,
                logService.getInternalLogProvider().getLog(DozerDbEditionModule.class),
                logService.getUserLog(DozerDbEditionModule.class));
        this.globalModule = globalModule;

        this.sslPolicyLoader =
                SslPolicyLoader.create(globalModule.getFileSystem(), globalConfig, logService.getInternalLogProvider());
        globalDependencies.satisfyDependency(sslPolicyLoader); // for bolt and web server
        globalDependencies.satisfyDependency(new DatabaseOperationCounts.Counter()); // for global metrics
        globalDependencies.satisfyDependency(new DatabaseStateMonitor.Counter()); // for global metrics

        globalDependencies.satisfyDependency(createAuthConfigProvider(globalModule));

        logProvider = globalModule.getLogService().getInternalLogProvider();
        // Kernel denial callbacks become bounded provider events; their diagnostic text is never logged. Neo4j's
        // own warn and info lines go to the security logger as written.
        securityLog = new org.dozerdb.security.ProviderSecurityLog(
                logProvider.getLog(org.neo4j.logging.log4j.LoggerTarget.SECURITY_LOGGER.getTarget()));
        globalDependencies.satisfyDependency(securityLog);
        // DozerDB delta: the hardened profile limits the addresses and files an import can reach.
        globalDependencies.satisfyDependency(org.dozerdb.security.HardenedImports.accessRules(
                securityLog,
                globalConfig,
                embedding.containsDependency(org.dozerdb.security.HardenedImports.Resolver.class)
                        ? embedding.resolveDependency(org.dozerdb.security.HardenedImports.Resolver.class)
                        : java.net.InetAddress::getAllByName));

        identityModule = tryResolveOrCreate(
                        ServerIdentityFactory.class,
                        globalModule.getExternalDependencyResolver(),
                        DefaultIdentityModule::fromGlobalModule)
                .create(globalModule);
        globalDependencies.satisfyDependency(identityModule);
        nativePolicy.serverId(identityModule.serverId().uuid().toString());
        nativePolicy.logs(
                logProvider.getLog(org.dozerdb.security.NativePolicy.class),
                logService.getUserLog(org.dozerdb.security.NativePolicy.class));
        nativePolicy.authenticationEnabled(globalConfig.get(GraphDatabaseSettings.auth_enabled));
        nativePolicy.nativeAuthentication(globalConfig
                .get(org.neo4j.configuration.DozerDbSettings.authentication_providers)
                .contains("native"));
        // Policy changes, privileged actions and refusals are written to the security log as they happen.
        var evidenceLog = new org.dozerdb.security.SecurityEvidenceLog(
                logProvider.getLog(org.neo4j.logging.log4j.LoggerTarget.SECURITY_LOGGER.getTarget()),
                logProvider.getLog(org.dozerdb.security.SecurityEvidenceLog.class));
        evidenceLog.serverId(identityModule.serverId().uuid().toString());
        globalDependencies.satisfyDependency(evidenceLog);
        nativePolicy.evidenceLog(evidenceLog);

        deviceMapper = DeviceMapper.UNKNOWN_MAPPER;
        globalDependencies.satisfyDependency(deviceMapper);

        // DozerDB delta: the tracker every connector reports its connections to also makes each HTTP/1.1 connection
        // compare header values exactly, before the connection reads its first request (see the class).
        connectionTracker = globalDependencies.satisfyDependency(
                new org.dozerdb.security.ExactHeaderConnections(createConnectionTracker()));
        databaseReferenceRepo = globalDependencies.satisfyDependency(new MapCachingDatabaseReferenceRepository());
    }

    /**
     * Creates and wires the database context provider, including the multi-database manager,
     * lifecycle service, panic listener, and system graph transaction listeners.
     *
     * @param globalModule the global module providing shared infrastructure
     * @return the configured database repository acting as the database context provider
     */
    @Override
    public DatabaseContextProvider<?> createDatabaseContextProvider(GlobalModule globalModule) {
        var databaseContextFactory = new DozerDbDatabaseContextFactory(
                globalModule,
                identityModule,
                getTransactionMonitorFactory(),
                getIndexMonitorFactory(),
                createIdContextFactory(globalModule),
                deviceMapper,
                new CommunityIOControllerService(),
                createCommitProcessFactory(),
                this);

        var databaseIdRepo = new MapCachingDatabaseIdRepository();
        var databaseRepository = new DatabaseRepository<StandaloneDatabaseContext>(databaseIdRepo);
        var rootDatabaseIdRepository = DozerDbEditionModule.tryResolveOrCreate(
                DatabaseIdRepository.class,
                globalModule.getExternalDependencyResolver(),
                () -> new SystemGraphDatabaseIdRepository(
                        () -> databaseRepository.getDatabaseContext(DatabaseId.SYSTEM_DATABASE_ID),
                        globalModule.getLogService().getInternalLogProvider()));
        var rootDatabaseReferenceRepository = DozerDbEditionModule.tryResolveOrCreate(
                DatabaseReferenceRepository.class,
                globalModule.getExternalDependencyResolver(),
                () -> new SystemGraphDatabaseReferenceRepository(databaseRepository::getSystemDatabaseContext));
        databaseIdRepo.setDelegate(rootDatabaseIdRepository);
        databaseReferenceRepo.setDelegate(rootDatabaseReferenceRepository);
        var databaseIdCacheCleaner = new DatabaseReferenceCacheClearingListener(databaseIdRepo, databaseReferenceRepo);

        var kernelPanicListener =
                new CommunityKernelPanicListener(globalModule.getDatabaseEventListeners(), databaseRepository);
        globalModule.getGlobalLife().add(kernelPanicListener);

        final MultiDatabaseManager multiDatabaseManager =
                new MultiDatabaseManager(globalModule, databaseRepository, databaseContextFactory);
        setupMultiDbSystemGraphAdapter(multiDatabaseManager);

        final var databaseLifecycles = new MultiDatabaseLifecycleService(
                multiDatabaseManager,
                databaseRepository,
                defaultDatabaseName(),
                globalModule.getLogService().getInternalLogProvider());
        databaseStateService = new CommunityDatabaseStateService(databaseRepository);

        globalModule.getGlobalLife().add(databaseLifecycles.systemDatabaseStarter());
        globalModule.getGlobalLife().add(databaseLifecycles.allDatabaseStarter());
        globalModule.getGlobalLife().add(databaseLifecycles.allDatabaseShutdown());
        globalModule.getGlobalDependencies().satisfyDependency(delegate(databaseRepository));
        globalModule.getGlobalDependencies().satisfyDependency(databaseStateService);

        globalModule
                .getTransactionEventListeners()
                .registerTransactionEventListener(SYSTEM_DATABASE_NAME, databaseIdCacheCleaner);

        defaultDatabaseInitializer = databaseLifecycles.defaultDatabaseStarter();

        globalModule
                .getGlobalDependencies()
                .satisfyDependency(SystemGraphComponents.UpgradeChecker.UPGRADE_ALWAYS_ALLOWED);

        return databaseRepository;
    }

    /**
     * This method 'setupMultiDbSystemGraphAdapter' is used to set up a transaction event listener for the system database in a multi-database context.
     * <p>
     * It registers an instance of 'SystemGraphTransactionEventListenerAdapter' as a transaction event listener
     * for the named system database. The purpose of this setup is to handle and manage events triggered by
     * transactions on the system database, enabling it to respond to changes made during these transactions.
     * <p>
     * The method accepts a DatabaseManager object as a parameter which is then used to create a new instance
     * of 'SystemGraphTransactionEventListenerAdapter'. This newly created instance is registered as the transaction
     * event listener for the system database.
     *
     * @param multiDatabaseManager - The DatabaseManager instance to be used for managing databases.
     *                             This is used in the creation of the 'SystemGraphTransactionEventListenerAdapter' instance.
     */
    protected void setupMultiDbSystemGraphAdapter(MultiDatabaseManager multiDatabaseManager) {

        globalModule
                .getTransactionEventListeners()
                .registerTransactionEventListener(
                        SYSTEM_DATABASE_NAME,
                        new SystemGraphTransactionEventListenerAdapter(multiDatabaseManager, globalModule));
    }

    /**
     * Creates the global read-only database checker using system graph lookups and registers
     * the corresponding listener and dependency.
     *
     * @param systemDatabaseProvider  provider for the system database
     * @param databaseIdRepository    repository for resolving database IDs
     * @param globalModule            the global module providing shared infrastructure
     */
    @Override
    public void createGlobalReadOnlyChecker(
            SystemDatabaseProvider systemDatabaseProvider,
            DatabaseIdRepository databaseIdRepository,
            GlobalModule globalModule) {
        globalReadOnlyChecker = createGlobalReadOnlyChecker(
                Set.of(SystemGraphReadOnlyDatabaseLookupFactory.DEFAULT_PROVIDER),
                systemDatabaseProvider,
                databaseIdRepository,
                ReadOnlyChangeListener.NO_OP,
                globalModule);
        globalModule
                .getGlobalLife()
                .add(new SystemGraphReadOnlyListener(
                        globalModule.getTransactionEventListeners(), globalReadOnlyChecker));
        globalModule.getGlobalDependencies().satisfyDependency(globalReadOnlyChecker);
    }

    /** {@inheritDoc} */
    @Override
    public Lifecycle createWebServer(
            DatabaseManagementService managementService,
            TransactionManager transactionManager,
            Dependencies globalDependencies,
            Config config,
            InternalLogProvider userLogProvider,
            DbmsInfo dbmsInfo) {
        return new CommunityNeoWebServer(
                managementService,
                transactionManager,
                globalDependencies,
                config,
                userLogProvider,
                dbmsInfo,
                globalModule.getMemoryPools(),
                globalModule.getGlobalMonitors(),
                globalModule.getGlobalClock());
    }

    /** {@inheritDoc} */
    @Override
    public TopologyInfoService createTopologyInfoService(DatabaseContextProvider<?> databaseContextProvider) {
        var detailsExtrasProvider = new DefaultDatabaseDetailsExtrasProvider(databaseContextProvider);
        return new DefaultTopologyInfoService(
                identityModule.serverId(),
                globalModule.getGlobalConfig(),
                databaseStateService,
                globalReadOnlyChecker,
                detailsExtrasProvider);
    }

    /** {@inheritDoc} */
    @Override
    public RoutingService createRoutingService(
            DatabaseContextProvider<?> databaseContextProvider, ClientRoutingDomainChecker clientRoutingDomainChecker) {
        var logService = globalModule.getLogService();
        var portRegister = globalModule.getConnectorPortRegister();
        var config = globalModule.getGlobalConfig();
        var logProvider = globalModule.getLogService().getInternalLogProvider();
        var databaseAvailabilityChecker = new DefaultDatabaseAvailabilityChecker(databaseContextProvider);

        LocalRoutingTableServiceValidator validator =
                new LocalRoutingTableServiceValidator(databaseAvailabilityChecker);
        SingleAddressRoutingTableProvider routingTableProvider = new SingleAddressRoutingTableProvider(
                portRegister, RoutingOption.ROUTE_WRITE_AND_READ, config, logProvider, ttlFromConfig(config));

        return new DefaultRoutingService(
                logService.getInternalLogProvider(),
                validator,
                routingTableProvider,
                routingTableProvider,
                clientRoutingDomainChecker,
                config,
                () -> true,
                defaultDatabaseResolver,
                databaseReferenceRepo,
                true,
                globalModule.getGlobalClock());
    }

    /** {@inheritDoc} */
    @Override
    public ProcedureConfig getProcedureConfig(Config config) {
        return new ProcedureConfig(config, false);
    }

    /** {@inheritDoc} */
    @Override
    protected AuthConfigProvider createAuthConfigProvider(GlobalModule globalModule) {
        // Browser reads the configured single sign-on providers from discovery.
        return new org.dozerdb.security.OidcDiscovery(
                globalModule.getGlobalConfig(),
                globalModule.getLogService().getUserLog(org.dozerdb.security.OidcDiscovery.class));
    }

    /** {@inheritDoc} */
    @Override
    public void registerDatabaseInitializers(GlobalModule globalModule, SystemDatabaseProvider systemDatabaseProvider) {
        registerSystemGraphInitializer(globalModule, systemDatabaseProvider);
        registerDefaultDatabaseInitializer(globalModule);
    }

    /**
     * Registers the system graph initializer in the global lifecycle.
     *
     * @param globalModule            the global module providing shared infrastructure
     * @param systemDatabaseProvider  provider for the system database
     */
    private void registerSystemGraphInitializer(
            GlobalModule globalModule, SystemDatabaseProvider systemDatabaseProvider) {
        var initializer = AbstractEditionModule.tryResolveOrCreate(
                SystemGraphInitializer.class,
                globalModule.getExternalDependencyResolver(),
                () -> new DefaultSystemGraphInitializer(systemDatabaseProvider::database, systemGraphComponents));
        globalModule.getGlobalDependencies().satisfyDependency(initializer);
        globalModule.getGlobalLife().add(initializer);
    }

    /**
     * Registers the default database initializer in the global lifecycle.
     *
     * @param globalModule the global module providing shared infrastructure
     */
    protected void registerDefaultDatabaseInitializer(GlobalModule globalModule) {
        globalModule.getGlobalLife().add(defaultDatabaseInitializer);
    }

    /** {@inheritDoc} */
    @Override
    public void registerSystemGraphComponents(
            SystemGraphComponents.Builder systemGraphComponentsBuilder, GlobalModule globalModule) {
        var config = globalModule.getGlobalConfig();
        var log = globalModule.getLogService().getInternalLogProvider();
        var clock = globalModule.getGlobalClock();
        var systemGraphComponent = new DefaultSystemGraphComponent(config, clock);
        var communityTopologyGraphComponentComponent = new CommunityTopologyGraphComponent(config, log);
        systemGraphComponentsBuilder.register(systemGraphComponent);
        systemGraphComponentsBuilder.register(communityTopologyGraphComponentComponent);
        registerSecurityGraphComponent(systemGraphComponentsBuilder, globalModule);
        this.systemGraphComponents = systemGraphComponentsBuilder.build();
    }

    /**
     * Registers the community security graph component in the system graph.
     *
     * @param systemGraphComponentsBuilder the builder for system graph components
     * @param globalModule                 the global module providing shared infrastructure
     */
    private void registerSecurityGraphComponent(
            SystemGraphComponents.Builder systemGraphComponentsBuilder, GlobalModule globalModule) {
        var config = globalModule.getGlobalConfig();
        var fileSystem = globalModule.getFileSystem();

        var communityComponent = CommunitySecurityModule.createSecurityComponent(
                config,
                fileSystem,
                logProvider,
                securityLog,
                globalModule.getOtherMemoryPool().getPoolMemoryTracker());

        systemGraphComponentsBuilder.register(communityComponent);
        if (config.get(GraphDatabaseSettings.auth_enabled)) {
            var external = globalModule.getExternalDependencyResolver();
            nativePolicy.migration(new org.dozerdb.security.SecurityMigration(
                    CommunitySecurityModule.getInitialUserRepositoryFile(config).getParent(),
                    external.containsDependency(org.dozerdb.security.SecurityMigration.Barrier.class)
                            ? external.resolveDependency(org.dozerdb.security.SecurityMigration.Barrier.class)
                            : org.dozerdb.security.SecurityMigration.Barrier.NONE,
                    logProvider.getLog(org.dozerdb.security.SecurityMigration.class),
                    config.get(org.neo4j.configuration.DozerDbSettings.security_hardened)));
            nativePolicy.hardened(config.get(org.neo4j.configuration.DozerDbSettings.security_hardened));
            systemGraphComponentsBuilder.register(nativePolicy);
        }
        // Also with authentication disabled: no login is admitted and no policy is enforced, yet a client can still
        // change users, roles and privileges, and those changes are recorded, attributed to no user.
        globalModule
                .getTransactionEventListeners()
                .registerTransactionEventListener(SYSTEM_DATABASE_NAME, nativePolicy.evidenceListener());
        globalModule.getGlobalDependencies().satisfyDependency(communityComponent);
    }

    /** {@inheritDoc} */
    @Override
    public void createSecurityModule(GlobalModule globalModule) {
        setSecurityProvider(makeSecurityModule(globalModule));
    }

    /** {@inheritDoc} */
    @Override
    public DatabaseReferenceRepository getDatabaseReferenceRepo() {
        return databaseReferenceRepo;
    }

    /**
     * Creates the security provider, either a full community security module (when auth is enabled)
     * or the no-auth provider.
     *
     * @param globalModule the global module providing shared infrastructure
     * @return the configured security provider
     */
    private SecurityProvider makeSecurityModule(GlobalModule globalModule) {
        if (globalModule.getGlobalConfig().get(GraphDatabaseSettings.auth_enabled)) {
            SecurityModule securityModule = new CommunitySecurityModule(
                    globalModule.getLogService(),
                    globalModule.getGlobalConfig(),
                    globalModule.getGlobalDependencies(),
                    securityLog);
            securityModule.setup();
            var external = globalModule.getExternalDependencyResolver();
            var providerSink = external.containsDependency(org.dozerdb.security.ProviderEvents.Sink.class)
                    ? external.resolveDependency(org.dozerdb.security.ProviderEvents.Sink.class)
                    : org.dozerdb.security.ProviderEvents.securityLog(
                            logProvider.getLog(org.neo4j.logging.log4j.LoggerTarget.SECURITY_LOGGER.getTarget()));
            var events = new org.dozerdb.security.ProviderEvents(
                    providerSink,
                    identityModule.serverId().uuid().toString(),
                    globalModule
                            .getGlobalConfig()
                            .get(org.neo4j.configuration.DozerDbSettings.log_successful_authentication),
                    globalModule
                            .getGlobalConfig()
                            .get(org.neo4j.configuration.DozerDbSettings.authentication_event_queue_capacity));
            securityLog.events(events);
            globalModule.getGlobalDependencies().satisfyDependency(events);
            globalModule.getGlobalLife().add(events);
            try {
                var procedures = globalModule
                        .getGlobalDependencies()
                        .resolveDependency(org.neo4j.kernel.api.procedure.GlobalProcedures.class);
                // Unsafe: provider-event health is security evidence, so a sandboxed plugin may not receive it. The
                // built-in procedure is registered with full access; an unrestricted plugin is the operator's choice.
                procedures.registerComponent(
                        org.dozerdb.security.ProviderEvents.HealthSource.class, context -> events::health, false);
                procedures.registerProcedure(org.dozerdb.security.AuthenticationHealthProcedure.class);
            } catch (org.neo4j.internal.kernel.api.exceptions.ProcedureException failure) {
                throw new IllegalStateException("Cannot register authentication evidence health", failure);
            }
            var nativeProvider = new org.dozerdb.security.NativeSecurityProvider(
                    securityModule, nativePolicy, defaultDatabaseName(), events);
            var configured = new org.dozerdb.security.OidcSecurityProvider(
                    globalModule.getGlobalConfig(),
                    nativeProvider,
                    nativePolicy,
                    defaultDatabaseName(),
                    events,
                    logProvider.getLog(org.dozerdb.security.OidcSecurityProvider.class));
            globalModule.getGlobalLife().add(configured);
            return configured;
        }
        String warning = "Authentication is disabled (dbms.security.auth_enabled=false): every client that reaches a"
                + " connector has full access without logging in. Changes to users, roles and privileges are"
                + " written to the security log attributed to '"
                + org.dozerdb.security.NativePolicy.AUTHENTICATION_DISABLED_ACTOR + "'.";
        var securityLogger = logProvider.getLog(org.neo4j.logging.log4j.LoggerTarget.SECURITY_LOGGER.getTarget());
        logProvider.getLog(DozerDbEditionModule.class).warn(warning);
        globalModule.getLogService().getUserLog(DozerDbEditionModule.class).warn(warning);
        securityLogger.warn(warning);
        return NoAuthSecurityProvider.INSTANCE;
    }

    /**
     * The default database's name as the system database and every {@code NamedDatabaseId} hold it. The setting
     * keeps the case it was written in, so its value is never compared with a database's name or handed on as one.
     */
    private String defaultDatabaseName() {
        return new NormalizedDatabaseName(globalModule.getGlobalConfig().get(initial_default_database)).name();
    }

    /** {@inheritDoc} */
    @Override
    public void createDefaultDatabaseResolver(SystemDatabaseProvider systemDatabaseProvider) {
        if (globalModule.getGlobalConfig().get(GraphDatabaseSettings.auth_enabled)) {
            var fallback = defaultDatabaseName();
            // NativePolicy validates the stored home. Resolve the database against the current catalog each time.
            // A home database that does not exist takes no effect until it is created, as in Neo4j (its
            // notification HOME_DATABASE_NOT_PRESENT says so): the session opens the default database meanwhile.
            this.defaultDatabaseResolver = new org.neo4j.kernel.database.DefaultDatabaseResolver() {
                @Override
                public String defaultDatabase(String username) {
                    if (username == null || username.isEmpty()) return fallback;
                    String home = nativePolicy.homeDatabase(username, fallback);
                    return home.equals(fallback)
                                    || databaseReferenceRepo.getByAlias(home).isPresent()
                            ? home
                            : fallback;
                }

                @Override
                public void clearCache() {}
            };
            return;
        }
        var defaultDatabaseResolver =
                new CommunityDefaultDatabaseResolver(globalModule.getGlobalConfig(), systemDatabaseProvider);
        globalModule
                .getTransactionEventListeners()
                .registerTransactionEventListener(SYSTEM_DATABASE_NAME, defaultDatabaseResolver);
        this.defaultDatabaseResolver = defaultDatabaseResolver;
    }

    /** {@inheritDoc} */
    @Override
    public BoltGraphDatabaseManagementServiceSPI createBoltDatabaseManagementServiceProvider() {
        // Bolt, the HTTP API and the Query API share the transaction manager built from this service.
        return new org.dozerdb.bolt.DropSafeBoltDatabaseService(
                globalModule.getGlobalDependencies().resolveDependency(BoltGraphDatabaseManagementServiceSPI.class));
    }

    /**
     * The transactional process factory for commit processing: the one the embedding code supplied as an
     * external dependency, if any, otherwise Neo4j's default.
     *
     * @return the commit process factory
     */
    protected TransactionalProcessFactory createCommitProcessFactory() {
        // Trusted embedding/test dependency, as the clock is: no setting, procedure or client can supply it.
        return tryResolveOrCreate(
                TransactionalProcessFactory.class,
                globalModule.getExternalDependencyResolver(),
                DefaultTransactionalProcessFactory::new);
    }

    /** {@inheritDoc} */
    @Override
    public void bootstrapQueryRouterServices(DatabaseManagementService databaseManagementService) {
        DatabaseContextProvider<? extends DatabaseContext> databaseRepository =
                globalModule.getGlobalDependencies().resolveDependency(DatabaseContextProvider.class);

        var queryRouterBootstrap = new CommunityQueryRouterBootstrap(
                globalModule.getGlobalLife(),
                globalModule.getGlobalDependencies(),
                globalModule.getLogService(),
                databaseRepository,
                databaseReferenceRepo,
                securityLog);
        globalModule
                .getGlobalDependencies()
                .satisfyDependency(queryRouterBootstrap.bootstrapServices(databaseManagementService));
    }

    /** {@inheritDoc} */
    @Override
    public ReadOnlyDatabases readOnlyDatabases() {
        return globalReadOnlyChecker;
    }

    /** {@inheritDoc} */
    @Override
    public SystemGraphComponents getSystemGraphComponents() {
        return systemGraphComponents;
    }
}
