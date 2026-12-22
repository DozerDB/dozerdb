/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.neo4j.dbms.database;

import static java.lang.String.format;
import static java.util.Objects.requireNonNull;
import static org.neo4j.configuration.GraphDatabaseSettings.initial_default_database;
import static org.neo4j.dbms.systemgraph.TopologyGraphDbmsModel.DATABASE_LABEL;
import static org.neo4j.kernel.database.NamedDatabaseId.NAMED_SYSTEM_DATABASE_ID;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.neo4j.configuration.Config;
import org.neo4j.configuration.DozerDbSettings;
import org.neo4j.dbms.api.DatabaseExistsException;
import org.neo4j.dbms.api.DatabaseExistsHelper;
import org.neo4j.dbms.api.DatabaseManagementException;
import org.neo4j.dbms.api.DatabaseManagementHelper;
import org.neo4j.dbms.systemgraph.TopologyGraphDbmsModel;
import org.neo4j.graphdb.Node;
import org.neo4j.graphdb.factory.module.GlobalModule;
import org.neo4j.kernel.database.Database;
import org.neo4j.kernel.database.DatabaseIdFactory;
import org.neo4j.kernel.database.NamedDatabaseId;
import org.neo4j.kernel.database.NormalizedDatabaseName;
import org.neo4j.logging.Log;
import org.neo4j.monitoring.ExceptionHandlerService;

/**
 * The {@code MultiDatabaseManager} class is responsible for managing the lifecycle of multiple databases
 * within the Neo4j instance. It offers methods for creating, starting, stopping, dropping, and listing databases.
 *
 * <p>Key Responsibilities:</p>
 * <ul>
 *   <li><strong>Creating a database:</strong> A synchronized method {@link #createDatabase(NamedDatabaseId)}
 *       creates a new database context and adds it to the database repository. It also checks if the
 *       database limit is exceeded.</li>
 *   <li><strong>Starting a database:</strong> Overloaded {@code startDatabase} methods start a database
 *       by either {@link NamedDatabaseId} or {@link StandaloneDatabaseContext}.</li>
 *   <li><strong>Stopping a database:</strong> Overloaded {@code stopDatabase} methods stop a database
 *       using different identifiers.</li>
 *   <li><strong>Dropping a database:</strong> {@link #dropDatabase(NamedDatabaseId)} stops, removes,
 *       and drops a database from the repository.</li>
 *   <li><strong>Listing databases:</strong> {@link #listAllNamedDatabaseIds(TopologyGraphDbmsModel.DatabaseStatus)}
 *       retrieves database IDs within a system database transaction, optionally filtering by status.</li>
 * </ul>
 *
 * <p>Dependencies:</p>
 * <ul>
 *   <li>{@link DatabaseRepository} for managing database contexts.</li>
 *   <li>{@link DatabaseContextFactory} for creating standalone database contexts.</li>
 *   <li>{@link GlobalModule} for logging and global dependencies like {@link DatabaseOperationCounts.Counter}.</li>
 * </ul>
 *
 * @see DatabaseRepository
 * @see StandaloneDatabaseContext
 */
public final class MultiDatabaseManager {

    private final DatabaseRepository<StandaloneDatabaseContext> databaseRepository;

    private final DatabaseContextFactory<StandaloneDatabaseContext, NamedDatabaseId> databaseContextFactory;
    private final Log log;
    /**
     * The database records already reported as unreadable, by element id and failure, so that each is warned about
     * once. Node ids are reused, so the failure is part of the key: a nameless record on the id of a node that was
     * once caught mid-drop fails differently and is still reported.
     */
    private final Set<String> unreadableReported = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private final DatabaseOperationCounts.Counter counter;

    private final Config config;

    private final ExceptionHandlerService exceptionHandlerService;

    private final DatabaseStoreInstrumentation instrumentation;

    private final DroppedStores droppedStores;

    private final DroppedStoreDumps dumps;

    /** The default database's name as the system graph holds it, normalised as the setting may not be. */
    private final String defaultDatabaseName;

    public MultiDatabaseManager(
            final GlobalModule globalModule,
            final DatabaseRepository<StandaloneDatabaseContext> databaseRepository,
            final DatabaseContextFactory<StandaloneDatabaseContext, NamedDatabaseId> databaseContextFactory) {
        this(globalModule, databaseRepository, databaseContextFactory, droppedStores(globalModule, databaseRepository));
    }

    /**
     * @param droppedStores the record of dropped databases whose files may remain; see {@link DroppedStores}
     */
    public MultiDatabaseManager(
            final GlobalModule globalModule,
            final DatabaseRepository<StandaloneDatabaseContext> databaseRepository,
            final DatabaseContextFactory<StandaloneDatabaseContext, NamedDatabaseId> databaseContextFactory,
            final DroppedStores droppedStores) {
        this(
                globalModule,
                databaseRepository,
                databaseContextFactory,
                droppedStores,
                new DroppedStoreDumps(
                        globalModule.getFileSystem(), globalModule.getNeo4jLayout(), globalModule.getGlobalConfig()));
    }

    /**
     * @param droppedStores the record of dropped databases whose files may remain; see {@link DroppedStores}
     * @param dumps         the writer of the dumps that drops ask for; see {@link DroppedStoreDumps}
     */
    public MultiDatabaseManager(
            final GlobalModule globalModule,
            final DatabaseRepository<StandaloneDatabaseContext> databaseRepository,
            final DatabaseContextFactory<StandaloneDatabaseContext, NamedDatabaseId> databaseContextFactory,
            final DroppedStores droppedStores,
            final DroppedStoreDumps dumps) {
        this.droppedStores = droppedStores;
        this.dumps = dumps;
        this.log = globalModule.getLogService().getInternalLogProvider().getLog(this.getClass());
        this.databaseRepository = databaseRepository;
        this.databaseContextFactory = databaseContextFactory;
        this.counter = globalModule.getGlobalDependencies().resolveDependency(DatabaseOperationCounts.Counter.class);
        this.config = globalModule.getGlobalConfig();
        this.defaultDatabaseName = new NormalizedDatabaseName(config.get(initial_default_database)).name();
        this.exceptionHandlerService = globalModule.getExceptionHandlerService();
        this.instrumentation = instrumentation(globalModule);
    }

    private static DatabaseStoreInstrumentation instrumentation(final GlobalModule globalModule) {
        final var dependencies = globalModule.getGlobalDependencies();
        return dependencies.containsDependency(DatabaseStoreInstrumentation.class)
                ? dependencies.resolveDependency(DatabaseStoreInstrumentation.class)
                : DatabaseStoreInstrumentation.NONE;
    }

    private static DroppedStores droppedStores(
            final GlobalModule globalModule, final DatabaseRepository<StandaloneDatabaseContext> databaseRepository) {
        final var dependencies = globalModule.getGlobalDependencies();
        return new DroppedStores(
                databaseRepository,
                globalModule.getFileSystem(),
                globalModule.getNeo4jLayout(),
                dependencies.containsDependency(org.dozerdb.security.SecurityEvidenceLog.class)
                        ? dependencies.resolveDependency(org.dozerdb.security.SecurityEvidenceLog.class)
                        : org.dozerdb.security.SecurityEvidenceLog.NONE,
                globalModule.getGlobalConfig());
    }

    /**
     * Creates a database with the specified name and registers it in the repository.
     * The database is in a started-ready state when initially created (not yet started).
     *
     * @param namedDatabaseId ID of database to create; must not be null
     * @return database context for the newly created database
     * @throws NullPointerException        if {@code namedDatabaseId} is null
     * @throws DatabaseExistsException     if the id, or another database of the same name, is already registered:
     *                                     the registered database keeps running and is not replaced
     * @throws DatabaseManagementException if the database limit has been exceeded, or if files of a database
     *                                     dropped under that name may remain
     */
    public synchronized StandaloneDatabaseContext createDatabase(final NamedDatabaseId namedDatabaseId) {
        requireNonNull(namedDatabaseId);
        log.info("Creating '%s'.", namedDatabaseId);
        refuseRegistered(namedDatabaseId);
        refuseDroppedStore(namedDatabaseId);
        checkDatabaseLimit(namedDatabaseId);
        final StandaloneDatabaseContext databaseContext = databaseContextFactory.create(namedDatabaseId);
        databaseRepository.add(namedDatabaseId, databaseContext);
        return databaseContext;
    }

    /**
     * Carries out a committed drop: stops the database, writes the dump of its files if the drop asked for one,
     * removes it from the repository, deletes its files and records that they are deleted. Until the record is
     * written the store's deletion stays pending, and no database is opened under the name (see
     * {@link DroppedStores}). If the dump cannot be written, nothing is deleted, and nothing is dumped or deleted
     * when a link would make the drop reach files not the database's alone
     * ({@link DroppedStores#requireOwnDirectories}).
     *
     * <p>A database that is not registered has nothing to stop. Its name's files are deleted only if a deletion
     * is still pending for the name: otherwise the drop has been completed already, and the files may be those
     * of a database created under the name since.</p>
     *
     * @param namedDatabaseId the ID of the database to drop
     * @throws DatabaseManagementException if stopping the database, deleting its files or recording it fails
     */
    public synchronized void dropDatabase(final NamedDatabaseId namedDatabaseId) {
        final Optional<StandaloneDatabaseContext> contextOptional =
                databaseRepository.getDatabaseContext(namedDatabaseId);
        if (contextOptional.isEmpty()) {
            log.warn("Database '%s' is not registered and cannot be stopped.", namedDatabaseId.name());
            completePendingDrop(namedDatabaseId.name());
            return;
        }
        completeDrop(namedDatabaseId.name(), Optional.of(Map.entry(namedDatabaseId, contextOptional.get())));
    }

    /**
     * Carries out the pending deletion of a store dropped under the name, if there is one, before a database of
     * that name is created. The outcome is written to the security log.
     *
     * @param databaseName the name about to be used
     * @throws DatabaseManagementException if a pending deletion could not be read or carried out: the name must
     *                                     not be used
     */
    public synchronized void completePendingDrop(final String databaseName) {
        if (pendingDrops().contains(databaseName)) completePending(databaseName);
    }

    /**
     * Carries out every pending deletion of a dropped store, as the server starts. Each outcome is written to the
     * security log. A deletion that fails is logged and left pending; {@link #createDatabase} then refuses its
     * name.
     *
     * @throws DatabaseManagementException if the pending deletions could not be read
     */
    public synchronized void completePendingDrops() {
        try {
            droppedStores.prepare();
        } catch (RuntimeException failure) {
            throw new DatabaseManagementException("The record of dropped databases could not be prepared.", failure);
        }
        for (final String databaseName : pendingDrops()) {
            try {
                completePending(databaseName);
            } catch (DatabaseManagementException failure) {
                log.error(
                        "The files of the dropped database '" + databaseName
                                + "' could not be deleted; no database is opened under that name.",
                        failure);
            }
        }
    }

    private Set<String> pendingDrops() {
        try {
            return droppedStores.pending();
        } catch (RuntimeException failure) {
            throw new DatabaseManagementException("The dropped databases could not be read.", failure);
        }
    }

    private void completePending(final String databaseName) {
        refuseProtectedDrop(databaseName);
        // Only the dropped database itself can still be registered under the name: none is created while its
        // deletion is pending.
        final var registered = databaseRepository.registeredDatabases().entrySet().stream()
                .filter(entry -> entry.getKey().name().equals(databaseName))
                .map(entry -> Map.entry(entry.getKey(), entry.getValue()))
                .findFirst();
        try {
            completeDrop(databaseName, registered);
        } catch (DatabaseManagementException failure) {
            droppedStores.logged(
                    DroppedStores.ACTION_DELETION,
                    databaseName,
                    org.dozerdb.security.SecurityEvidenceLog.FAILED,
                    DroppedStores.REASON_EFFECTS_POSSIBLE);
            throw failure;
        }
        droppedStores.logged(
                DroppedStores.ACTION_DELETION,
                databaseName,
                org.dozerdb.security.SecurityEvidenceLog.COMPLETED,
                DroppedStores.REASON_DROP_COMMITTED);
    }

    private void completeDrop(
            final String databaseName,
            final Optional<Map.Entry<NamedDatabaseId, StandaloneDatabaseContext>> registered) {
        refuseProtectedDrop(databaseName);

        // --- Stop ---
        if (registered.isPresent()) {
            try {
                log.info("Stopping database '%s' before dropping.", databaseName);
                this.stopDatabase(registered.get().getValue());
            } catch (Exception e) {
                log.error("Failed to stop database '%s' before dropping. Error: %s", databaseName, e.getMessage());
                throw new DatabaseManagementException("Failed to stop the database before dropping.", e);
            }
        }

        // --- Reach ---
        // Before anything is dumped or removed: the database's own drop deletes the store directory its layout
        // names, and a link can make that another database's. Refused, the files are kept and the deletion stays
        // pending.
        final Optional<org.neo4j.io.layout.DatabaseLayout> opened =
                registered.map(entry -> entry.getValue().database().getDatabaseLayout());
        requireOwnDirectories(databaseName, opened);

        // --- Dump ---
        dumpIfAsked(databaseName);

        // --- Drop ---
        try {
            log.info("Dropping database '%s'.", databaseName);
            if (registered.isPresent()) {
                databaseRepository.remove(registered.get().getKey());
                registered.get().getValue().database().prepareToDrop();
            }
            instrumentation.deletingStore(databaseName);
            // Linked log and script directories are removed as links, as the database's own drop would, and
            // logged first; what they point to is kept.
            final Optional<java.nio.file.Path> linkedStore = droppedStores.removeLinks(databaseName, opened);
            if (registered.isPresent()) registered.get().getValue().database().drop();
            // Deletes whatever the database's own drop left or, when it is not registered, everything.
            droppedStores.delete(databaseName);
            if (linkedStore.isPresent()) droppedStores.deleteLinkedStore(databaseName, linkedStore.get());
            droppedStores.completed(databaseName);
            log.info("Dropped database '%s' successfully.", databaseName);
        } catch (Exception e) {
            log.error("Failed to drop database '%s'. Error: %s", databaseName, e.getMessage());
            throw new DatabaseManagementException("Failed to drop the database.", e);
        }
    }

    /**
     * Refuses a committed drop, before anything is dumped, removed or deleted, whose store directory is a link
     * that would reach files not the dropped database's alone. The refusal is written to the security log.
     *
     * @throws DatabaseManagementException if it is refused or the name names no database directory
     */
    private void requireOwnDirectories(
            final String databaseName, final Optional<org.neo4j.io.layout.DatabaseLayout> opened) {
        try {
            droppedStores.requireOwnDirectories(databaseName, opened);
        } catch (DroppedStores.LinkedDirectoryException linked) {
            log.error("Refused to delete the files of database '%s': %s", databaseName, linked.getMessage());
            droppedStores.logged(
                    DroppedStores.ACTION_DELETION,
                    databaseName,
                    org.dozerdb.security.SecurityEvidenceLog.REFUSED,
                    DroppedStores.REASON_DIRECTORY_LINKED);
            throw new DatabaseManagementException(
                    "The database's store directory is a link to files that are not its alone; its files are kept.",
                    linked);
        } catch (Exception e) {
            log.error("Failed to drop database '%s'. Error: %s", databaseName, e.getMessage());
            throw new DatabaseManagementException("Failed to drop the database.", e);
        }
    }

    /**
     * Writes the dump of a dropped, stopped database's files if its drop asked for one ({@code DUMP DATA}) and
     * the dump is not written yet. The outcome is written to the security log. A dump that cannot be written
     * fails the drop here, before anything is removed or deleted: the files are kept and the deletion stays
     * pending, so the name stays closed until the dump has been written.
     *
     * @param databaseName the name of the dropped database
     * @throws DatabaseManagementException if the request could not be read or the dump could not be written
     */
    private void dumpIfAsked(final String databaseName) {
        try {
            final var request = droppedStores.pendingDump(databaseName);
            if (request.isEmpty()) return;
            log.info("Dumping database '%s' before dropping.", databaseName);
            instrumentation.dumpingStore(databaseName);
            final var archive = dumps.write(databaseName, request.get());
            if (archive.isEmpty()) {
                // No store directory: nothing can be dumped and nothing is lost by the deletion that follows.
                log.warn("Database '%s' has no store files; no dump was written.", databaseName);
                droppedStores.logged(
                        DroppedStoreDumps.ACTION_DUMP,
                        databaseName,
                        org.dozerdb.security.SecurityEvidenceLog.FAILED,
                        DroppedStoreDumps.REASON_NO_STORE);
                return;
            }
            log.info("Dumped database '%s' to '%s'.", databaseName, archive.get());
            droppedStores.logged(
                    DroppedStoreDumps.ACTION_DUMP,
                    databaseName,
                    org.dozerdb.security.SecurityEvidenceLog.COMPLETED,
                    DroppedStores.REASON_DROP_COMMITTED);
        } catch (Exception e) {
            log.error("Failed to dump database '" + databaseName + "' before dropping; its files are kept.", e);
            droppedStores.logged(
                    DroppedStoreDumps.ACTION_DUMP,
                    databaseName,
                    org.dozerdb.security.SecurityEvidenceLog.FAILED,
                    DroppedStoreDumps.REASON_NOT_WRITTEN);
            throw new DatabaseManagementException(
                    "Failed to write the dump that DUMP DATA asks for; the database's files are kept.", e);
        }
    }

    /**
     * Refuses to stop, remove or delete the system database, or the default database while it is registered,
     * whatever a record of a drop names. The planner refuses both drops and the adapter ignores them, so no
     * committed command reaches here with either; this is the last line, before anything is stopped. Files
     * dropped under the default database's name are still deleted at the start, before it is created.
     *
     * @param databaseName the name a drop or a record of one names
     * @throws DatabaseManagementException for the system database or the registered default database
     */
    private void refuseProtectedDrop(final String databaseName) {
        final String name = new NormalizedDatabaseName(databaseName).name();
        final boolean system = NAMED_SYSTEM_DATABASE_ID.name().equals(name);
        final boolean runningDefault = defaultDatabaseName.equals(name)
                && databaseRepository.registeredDatabases().keySet().stream()
                        .anyMatch(id -> id.name().equals(name));
        if (!system && !runningDefault) return;
        final String which = system ? "system" : "default";
        log.error("Refused to drop database '%s': the %s database is never dropped.", name, which);
        throw DatabaseManagementHelper.internalError(
                getClass().getSimpleName(),
                format("Database '%s' is not dropped: the %s database is never dropped.", name, which));
    }

    /**
     * Refuses to create a database whose id is registered, or whose name another registered database has. A
     * second context would replace the first in the repository while the first keeps running, and both would
     * open the store directory, which is named after the database. A replaced database is dropped, and so no
     * longer registered, before its successor is created.
     */
    private void refuseRegistered(final NamedDatabaseId namedDatabaseId) {
        final boolean registered = databaseRepository.registeredDatabases().keySet().stream()
                .anyMatch(id -> id.equals(namedDatabaseId) || id.name().equals(namedDatabaseId.name()));
        if (!registered) return;
        log.error("Refused to create '%s': a database of that name is already registered.", namedDatabaseId);
        throw DatabaseExistsHelper.failedCreateDatabaseBecauseAliasExists(namedDatabaseId.name());
    }

    /**
     * Refuses to open a database while files of a database dropped under its name may remain, or while the
     * record of dropped databases cannot be read. Each refusal is written to the security log. The system
     * database, which holds the record, is never dropped.
     */
    private void refuseDroppedStore(final NamedDatabaseId namedDatabaseId) {
        if (namedDatabaseId.isSystemDatabase()) return;
        final Set<String> pending;
        try {
            pending = pendingDrops();
        } catch (DatabaseManagementException unreadable) {
            // Fail closed, with evidence: a store that could not be checked is not opened.
            droppedStores.logged(
                    DroppedStores.ACTION_OPEN,
                    namedDatabaseId.name(),
                    org.dozerdb.security.SecurityEvidenceLog.REFUSED,
                    DroppedStores.REASON_RECORD_UNREADABLE);
            throw unreadable;
        }
        if (!pending.contains(namedDatabaseId.name())) return;
        droppedStores.logged(
                DroppedStores.ACTION_OPEN,
                namedDatabaseId.name(),
                org.dozerdb.security.SecurityEvidenceLog.REFUSED,
                DroppedStores.REASON_STORE_REMAINS);
        throw DatabaseManagementHelper.internalError(
                getClass().getSimpleName(),
                format(
                        "Database '%s' is not opened: the files of a database dropped under that name have not"
                                + " been deleted.",
                        namedDatabaseId.name()));
    }

    /**
     * Starts the database identified by the given {@link NamedDatabaseId}.
     * If starting fails, the error is logged but not propagated.
     *
     * @param namedDatabaseId the ID of the database to start
     * @throws DatabaseManagementException if the database context is not found in the repository
     */
    public void startDatabase(final NamedDatabaseId namedDatabaseId) {
        try {
            final Optional<StandaloneDatabaseContext> contextOptional =
                    databaseRepository.getDatabaseContext(namedDatabaseId);
            this.startDatabase(contextOptional.get());
        } catch (Exception e) {
            logError("Failed to start " + namedDatabaseId, e);
        }
    }

    /**
     * Starts the database within the given context.
     * If starting fails, the context is marked as failed with an {@link UnableToStartDatabaseException}.
     *
     * @param context the database context to start
     */
    public void startDatabase(final StandaloneDatabaseContext context) {
        final var namedDatabaseId = context.database().getNamedDatabaseId();
        try {
            log.info("Starting '%s'.", namedDatabaseId);
            final Database database = context.database();
            database.start();
            this.counter.increaseStartCount();
        } catch (Throwable t) {
            logError("Failed to start " + namedDatabaseId, t);
            context.fail(UnableToStartDatabaseException.unableToStartDb(namedDatabaseId, t));
        }
    }

    /**
     * Stops the database within the given context. Clears any prior failure state before
     * attempting the stop so that earlier panics are not misinterpreted as shutdown failures.
     *
     * @param context the database context to stop
     */
    public void stopDatabase(final StandaloneDatabaseContext context) {
        final var namedDatabaseId = context.database().getNamedDatabaseId();
        // Make sure that any failure (typically database panic) that happened until now is not interpreted as shutdown
        // failure
        context.clearFailure();
        try {
            log.info("Stopping '%s'.", namedDatabaseId);
            final Database database = context.database();
            database.stop();
            log.info("Stopped '%s' successfully.", namedDatabaseId);
            this.counter.increaseStopCount();
        } catch (Throwable t) {
            logError("Failed to stop " + namedDatabaseId, t);
            context.fail(DatabaseManagementHelper.internalError(
                    getClass().getSimpleName(), format("An error occurred! Unable to stop `%s`.", namedDatabaseId), t));
        }
    }

    /**
     * Logs a lifecycle failure and reports it to the exception handler service, as upstream's
     * database lifecycles do, so registered handlers observe start and stop failures.
     */
    private void logError(final String message, final Throwable t) {
        log.error(message, t);
        exceptionHandlerService.raiseException(message, t);
    }

    /**
     * Stops the database identified by the given {@link NamedDatabaseId}.
     * If the database is not found, a warning is logged and the method returns without error.
     *
     * @param namedDatabaseId the ID of the database to stop
     */
    public void stopDatabase(final NamedDatabaseId namedDatabaseId) {
        final Optional<StandaloneDatabaseContext> contextOptional =
                databaseRepository.getDatabaseContext(namedDatabaseId);

        if (contextOptional.isEmpty()) {
            log.warn("Database '%s' does not exist and cannot be stopped.", namedDatabaseId.name());
            return;
        }

        final StandaloneDatabaseContext context = contextOptional.get();
        this.stopDatabase(context);
    }

    /**
     * Checks whether creating a new database would exceed the configured maximum.
     *
     * @param namedDatabaseId the ID of the database being created (used in the error message)
     * @throws DatabaseManagementException if the database limit has been reached
     */
    private void checkDatabaseLimit(final NamedDatabaseId namedDatabaseId) {
        final int maxDatabases =
                Optional.ofNullable(config.get(DozerDbSettings.max_databases)).orElse(100);
        if (databaseRepository.registeredDatabases().size() >= maxDatabases) {
            throw DatabaseManagementHelper.internalError(
                    getClass().getSimpleName(),
                    format(
                            "Could not create database: %s because you have exceeded the limit of %d.",
                            namedDatabaseId.name(), maxDatabases));
        }
    }

    /**
     * Converts a given {@link Node} object into a {@link NamedDatabaseId}.
     *
     * <p>This method extracts the "name" and "uuid" properties from the provided Node,
     * using them to create a NamedDatabaseId object.</p>
     *
     * @param node the Node object containing the database properties
     * @return a NamedDatabaseId object created from the extracted name and UUID
     * @throws IllegalArgumentException if "name" or "uuid" properties are missing or if "uuid" is not a valid UUID
     */
    public NamedDatabaseId namedDatabaseIdFromNode(final Node node) {
        final String gdbName = (String) node.getProperty("name");
        if (gdbName == null) {
            throw new IllegalArgumentException("Node is missing required 'name' property.");
        }
        final String uuidString = (String) node.getProperty("uuid");
        if (uuidString == null) {
            throw new IllegalArgumentException("Node is missing required 'uuid' property.");
        }
        final UUID gdbUuid = UUID.fromString(uuidString);
        return DatabaseIdFactory.from(gdbName, gdbUuid);
    }

    /**
     * Retrieves a set of all named database IDs within the system.
     *
     * <p>This method begins a transaction with the system database and retrieves all nodes
     * with the {@code DATABASE_LABEL}. It then maps each node to a {@link NamedDatabaseId}
     * and collects them into a set.</p>
     *
     * <p>A failed lookup propagates, so a caller planning a database change fails instead of
     * committing a change it could not resolve.</p>
     *
     * @return a set of NamedDatabaseId objects representing all named database IDs, never null
     */
    public Set<NamedDatabaseId> listAllNamedDatabaseIds() {
        return listAllNamedDatabaseIds(null);
    }

    /**
     * Resolves a committed database node by its element id, in a transaction of its own that sees
     * committed state only, as {@link #listAllNamedDatabaseIds()} does.
     *
     * <p>A lookup failure other than a missing node propagates, so a caller planning a database
     * change fails instead of committing a change it could not resolve.</p>
     *
     * @param elementId the element id of a node in the system database
     * @return the database's id, or empty if no committed database node has that element id
     */
    public Optional<NamedDatabaseId> committedDatabaseForElementId(final String elementId) {
        instrumentation.resolvingDatabases();
        try (var transaction = this.databaseRepository
                .getDatabaseContext(NAMED_SYSTEM_DATABASE_ID)
                .orElseThrow()
                .databaseFacade()
                .beginTx()) {
            final Node node = transaction.getNodeByElementId(elementId);
            return node.hasLabel(DATABASE_LABEL) ? Optional.of(namedDatabaseIdFromNode(node)) : Optional.empty();
        } catch (org.neo4j.graphdb.NotFoundException missing) {
            return Optional.empty();
        }
    }

    /**
     * Retrieves a set of named database IDs, optionally filtered by status.
     *
     * <p>Opens a transaction against the system database, finds all nodes with the
     * {@code DATABASE_LABEL}, and filters by the specified database status. If
     * {@code databaseStatus} is null, all databases are included.</p>
     *
     * <p>A database node whose name cannot be read is skipped and reported once as a warning: a concurrent drop is
     * deleting it, or it is a record an earlier version left without its name. Any other failed lookup propagates.
     * An empty set means that no database matches.</p>
     *
     * @param databaseStatus the status to filter by, or null to include all databases
     * @return a set of matching {@link NamedDatabaseId} objects, never null
     */
    public Set<NamedDatabaseId> listAllNamedDatabaseIds(final TopologyGraphDbmsModel.DatabaseStatus databaseStatus) {

        instrumentation.resolvingDatabases();
        try (var transaction = this.databaseRepository
                .getDatabaseContext(NAMED_SYSTEM_DATABASE_ID)
                .orElseThrow()
                .databaseFacade()
                .beginTx()) {

            final var result = new java.util.HashSet<NamedDatabaseId>();
            try (var nodes = transaction.findNodes(DATABASE_LABEL)) {
                while (nodes.hasNext()) {
                    final Node node = nodes.next();
                    final String nodeStatus;
                    final NamedDatabaseId dbId;
                    try {
                        nodeStatus = (String) node.getProperty("status", "UNKNOWN");
                        dbId = namedDatabaseIdFromNode(node);
                    } catch (org.neo4j.graphdb.NotFoundException unreadable) {
                        // Reads take no locks and see a committing drop's records as they are applied, so the node
                        // can lack the name and uuid every database node is created with, or be gone; a read a moment
                        // later would not return it. A record can also stay without its name: in earlier versions a
                        // CREATE DATABASE whose name was taken could commit such records where assertions were enabled,
                        // and every caller, the startup loops included, then skips one that an earlier version left.
                        // Either way it names no database to act on; it is reported once, as a warning.
                        if (unreadableReported.add(node.getElementId() + " " + unreadable.getMessage())) {
                            log.warn(
                                    "Skipped database record %s whose name cannot be read: a DROP DATABASE is "
                                            + "removing it, or an earlier version left it without a name when a "
                                            + "CREATE DATABASE lost a race for that name. It names no database and "
                                            + "is ignored. %s",
                                    node.getElementId(), unreadable.getMessage());
                        }
                        continue;
                    }
                    log.debug("Database Name: %s, Status: %s", dbId.name(), nodeStatus);
                    if (databaseStatus == null || databaseStatus.statusName().equals(nodeStatus)) result.add(dbId);
                }
            }

            log.debug("Returning Named Database IDs: %s", result);
            return result;
        }
    }
}
