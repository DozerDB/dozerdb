/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.neo4j.graphdb.factory.module.edition;

import static org.neo4j.configuration.GraphDatabaseSettings.initial_default_database;
import static org.neo4j.kernel.database.NamedDatabaseId.NAMED_SYSTEM_DATABASE_ID;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import org.neo4j.configuration.Config;
import org.neo4j.dbms.database.MultiDatabaseManager;
import org.neo4j.dbms.systemgraph.TopologyGraphDbmsModel;
import org.neo4j.graphdb.GraphDatabaseService;
import org.neo4j.graphdb.Node;
import org.neo4j.graphdb.Transaction;
import org.neo4j.graphdb.event.TransactionData;
import org.neo4j.graphdb.event.TransactionEventListenerAdapter;
import org.neo4j.graphdb.factory.module.GlobalModule;
import org.neo4j.kernel.database.NamedDatabaseId;
import org.neo4j.logging.InternalLog;

/**
 * Listens for transaction events on the system graph database to detect database lifecycle changes
 * (creation, status transitions, and deletion) and delegates to the {@link MultiDatabaseManager}.
 *
 * <p>This adapter handles three scenarios. Each is recognised before commit, while the system
 * transaction can still read its own changes, and carried out only after the commit: a system
 * transaction that is refused or fails changes no database.</p>
 * <ul>
 *   <li><strong>Status change:</strong> When a database node's {@code status} property changes
 *       between committed values, the adapter starts or stops the corresponding database.</li>
 *   <li><strong>Deletion:</strong> When a node with the {@code DELETED_DATABASE_LABEL} is created,
 *       the adapter drops the corresponding database.</li>
 *   <li><strong>Creation:</strong> When a node with the {@code DATABASE_LABEL} is created, the
 *       adapter creates the database and starts it if its status is {@code online}.</li>
 * </ul>
 *
 * <p>The database a start, stop or drop names is resolved before commit, because a dropped
 * database is no longer listed once its transaction has committed. A created database is resolved
 * after commit, because it is listed only then. One transaction can order a drop and a creation of
 * the same name ({@code CREATE OR REPLACE DATABASE}): the old database is dropped first, then the
 * new one is created.</p>
 *
 * <p>An explicit system transaction can hold several commands. Each database node is planned on
 * its own, so every database the transaction stops, starts, drops or creates is acted on.</p>
 *
 * <p>Drops and creations of the system and default databases are ignored by this adapter; a
 * status change of the default database starts or stops it.</p>
 *
 * <p>A drop deletes the database's files after the commit. If that does not finish, the files are
 * deleted before the name is used again: see {@link org.neo4j.dbms.database.DroppedStores}.</p>
 *
 * @see MultiDatabaseManager
 */
public class SystemGraphTransactionEventListenerAdapter extends TransactionEventListenerAdapter<Object> {

    private static final String PROPERTY_STATUS = "status";
    private static final String PROPERTY_NAME = "name";
    private static final String PROPERTY_ACCESS = "access";
    private static final String UNKNOWN = "unknown";

    protected final Config config;
    private final MultiDatabaseManager databaseManager;
    private final List<String> gdbsToIgnore;

    private final InternalLog log;
    private final org.dozerdb.security.SecurityEvidenceLog evidenceLog;

    /**
     * Constructs the adapter with the given database manager and global module.
     *
     * @param multiDatabaseManager the manager for multi-database lifecycle operations
     * @param globalModule         the global module providing configuration and logging
     */
    public SystemGraphTransactionEventListenerAdapter(
            final MultiDatabaseManager multiDatabaseManager, final GlobalModule globalModule) {

        this.databaseManager = multiDatabaseManager;
        var dependencies = globalModule.getGlobalDependencies();
        evidenceLog =
                dependencies != null && dependencies.containsDependency(org.dozerdb.security.SecurityEvidenceLog.class)
                        ? dependencies.resolveDependency(org.dozerdb.security.SecurityEvidenceLog.class)
                        : org.dozerdb.security.SecurityEvidenceLog.NONE;
        this.config = globalModule.getGlobalConfig();
        log = globalModule.getLogService().getInternalLogProvider().getLog(this.getClass());

        // Normalised as the system graph and the planner hold it; the setting may be written in another case.
        final String defaultDatabaseName =
                new org.neo4j.kernel.database.NormalizedDatabaseName(config.get(initial_default_database)).name();
        final String systemDatabaseName = NAMED_SYSTEM_DATABASE_ID.name();
        gdbsToIgnore = List.of(defaultDatabaseName, systemDatabaseName);
    }

    /**
     * Retrieves the {@link NamedDatabaseId} for a database with the specified name by searching
     * all registered databases.
     *
     * @param nameToFind the name of the database to find
     * @return an Optional containing the database ID if found, or empty if not found
     */
    public Optional<NamedDatabaseId> getNamedDatabaseIdForName(final String nameToFind) {
        return this.databaseManager.listAllNamedDatabaseIds().stream()
                .filter(namedDatabaseId -> namedDatabaseId.name().equals(nameToFind))
                .findFirst();
    }

    /**
     * Recognises the start, stop, drop or creation this transaction orders and resolves the database
     * a start, stop or drop names. Nothing is started, stopped, dropped or created here: the
     * transaction may still be refused or fail.
     *
     * @param txData          the changes that will be committed in this transaction
     * @param transaction     the ongoing transaction
     * @param databaseService the underlying database service
     * @return the {@link Planned} work for {@link #afterCommit}
     */
    @Override
    public Object beforeCommit(
            final TransactionData txData, final Transaction transaction, final GraphDatabaseService databaseService) {
        final var nodes = changesByNode(txData);
        final Set<String> created = elementIds(txData.createdNodes());
        final var planned = new Planned(
                lifecycleChange(txData, transaction, nodes, created),
                plannedEffects(nodes),
                createdDatabases(txData, nodes));
        // A name whose earlier, committed drop left files is not reused before they are deleted: the deletion is
        // carried out now, and if it cannot be, this transaction fails and creates nothing.
        planned.created().forEach(database -> databaseManager.completePendingDrop(database.name()));
        return planned;
    }

    /**
     * What one system transaction orders: its security-log description, the start, stop or drop
     * effects resolved before commit, and the databases it creates.
     */
    private record Planned(Change change, List<Runnable> effects, List<Created> created) {}

    /** A database this transaction creates, and whether its committed status asks for it to run. */
    private record Created(String name, boolean start) {}

    /** A user's database administration, described before commit and written to the security log after it. */
    private record Change(
            String resources,
            org.neo4j.internal.kernel.api.security.SecurityContext context,
            org.dozerdb.security.SecurityEvidenceLog.Correlation correlation) {}

    private void written(Object state, String outcome, String reason) {
        if (state instanceof Planned planned && planned.change() != null) {
            var change = planned.change();
            evidenceLog.action(
                    "DATABASE_ADMINISTRATION",
                    change.resources(),
                    outcome,
                    reason,
                    change.context(),
                    change.correlation());
        }
    }

    /**
     * Describes a user's database administration for the security log, from what the transaction
     * reports and from committed reads of its own; nothing is read through the committing
     * transaction. A database that cannot be resolved is named {@code unknown} and the line is still
     * written; the cause goes to the debug log by exception type.
     *
     * @param data        the changes that will be committed in this transaction
     * @param transaction the committing transaction, for its security context and correlation
     * @param nodes       the changes of each node in this transaction
     * @param created     the element ids of the nodes this transaction creates
     * @return the description, or null if the transaction changes no database node or has no user
     */
    private Change lifecycleChange(
            final TransactionData data,
            final Transaction transaction,
            final Map<String, NodeChanges> nodes,
            final Set<String> created) {
        if (data.username() == null || data.username().isEmpty()) return null;
        final var kernel = ((org.neo4j.kernel.impl.coreapi.TransactionImpl) transaction).kernelTransaction();
        final var context = kernel.securityContext();
        final var names = new DatabaseNames(nodes, created);
        final var resources = new TreeSet<String>();
        for (final var property : data.assignedNodeProperties()) {
            final String id = property.entity().getElementId();
            names.of(id).ifPresent(name -> resources.add(name + ":" + property.key()));
        }
        final Set<String> deleted = elementIds(data.deletedNodes());
        for (final var property : data.removedNodeProperties()) {
            final String id = property.entity().getElementId();
            if (deleted.contains(id)) continue;
            names.of(id).ifPresent(name -> resources.add(name + ":" + property.key()));
        }
        org.dozerdb.security.SecurityEvidenceLog.Correlation correlation;
        try {
            correlation = org.dozerdb.security.SecurityEvidenceLog.Correlation.capture(kernel, "system");
        } catch (RuntimeException unavailable) {
            names.failures.add(unavailable.getClass().getSimpleName());
            correlation = org.dozerdb.security.SecurityEvidenceLog.Correlation.UNKNOWN;
        }
        if (!names.failures.isEmpty())
            log.warn(
                    "A system transaction's database administration could not be fully resolved for the security log: %s",
                    String.join(",", names.failures));
        if (resources.isEmpty()) return null;
        return new Change(String.join(",", resources), context, correlation);
    }

    /**
     * Resolves, for one security log description, the database each changed node stands for. A node
     * this transaction creates is known from its assigned labels and name; any other node is resolved
     * once by a committed read. A failed read records its exception type and names the database
     * {@code unknown}, but only for a node whose changes are database properties.
     */
    private final class DatabaseNames {
        private final Map<String, NodeChanges> nodes;
        private final Set<String> created;
        private final Map<String, Optional<String>> resolved = new HashMap<>();
        private final Set<String> failures = new TreeSet<>();

        private DatabaseNames(final Map<String, NodeChanges> nodes, final Set<String> created) {
            this.nodes = nodes;
            this.created = created;
        }

        /**
         * The name of the database the node stands for.
         *
         * @param elementId the element id of a node this transaction changes
         * @return the name, {@code unknown}, or empty if the node is no database node
         */
        private Optional<String> of(final String elementId) {
            final NodeChanges changes = nodes.get(elementId);
            if (changes != null
                    && (changes.labels.contains(TopologyGraphDbmsModel.DATABASE_LABEL.name())
                            || changes.labels.contains(TopologyGraphDbmsModel.DELETED_DATABASE_LABEL.name())))
                return Optional.of(changes.name == null ? UNKNOWN : changes.name);
            if (created.contains(elementId)) return Optional.empty();
            return resolved.computeIfAbsent(elementId, id -> {
                try {
                    return databaseManager.committedDatabaseForElementId(id).map(NamedDatabaseId::name);
                } catch (RuntimeException unavailable) {
                    failures.add(unavailable.getClass().getSimpleName());
                    return changes != null && changes.databaseProperty ? Optional.of(UNKNOWN) : Optional.empty();
                }
            });
        }
    }

    private static Set<String> elementIds(final Iterable<Node> nodes) {
        final var ids = new HashSet<String>();
        for (final Node node : nodes) ids.add(node.getElementId());
        return ids;
    }

    /**
     * What this transaction assigned to one system graph node, taken from the transaction's own
     * change report; the node itself is never read through the committing transaction, whose user
     * may not be allowed to see it.
     */
    private static final class NodeChanges {
        private String name;
        /** Whether a {@code status} or {@code access} property, which only database nodes carry, changed. */
        private boolean databaseProperty;

        private boolean statusAssigned;
        private Object status;
        private Object committedStatus;
        private final Set<String> labels = new HashSet<>();
    }

    /**
     * Groups this transaction's assigned properties and labels by node element id, in report order.
     *
     * @param txData the changes that will be committed in this transaction
     * @return the changes of each node
     */
    private static Map<String, NodeChanges> changesByNode(final TransactionData txData) {
        final var nodes = new LinkedHashMap<String, NodeChanges>();
        for (final var property : txData.assignedNodeProperties()) {
            final var changes = nodes.computeIfAbsent(property.entity().getElementId(), id -> new NodeChanges());
            if (PROPERTY_STATUS.equals(property.key()) || PROPERTY_ACCESS.equals(property.key()))
                changes.databaseProperty = true;
            if (PROPERTY_NAME.equals(property.key())) {
                changes.name = String.valueOf(property.value());
            } else if (PROPERTY_STATUS.equals(property.key())) {
                changes.statusAssigned = true;
                changes.status = property.value();
                changes.committedStatus = property.previouslyCommittedValue();
            }
        }
        for (final var label : txData.assignedLabels()) {
            nodes.computeIfAbsent(label.node().getElementId(), id -> new NodeChanges())
                    .labels
                    .add(label.label().name());
        }
        return nodes;
    }

    /**
     * The start, stop and drop effects this transaction orders, one per database node, each with the
     * database resolved now: status changes of committed database nodes first, then drops. A
     * status-changed node is resolved through a committed read by its element id.
     *
     * @param nodes the changes of each node in this transaction
     * @return the effects to run after the commit
     */
    private List<Runnable> plannedEffects(final Map<String, NodeChanges> nodes) {
        final var effects = new ArrayList<Runnable>();
        for (final var node : nodes.entrySet()) {
            final NodeChanges changes = node.getValue();
            // A node created in this transaction has no committed status; its creation is planned apart.
            if (!changes.statusAssigned || changes.committedStatus == null) continue;
            final String newStatus = String.valueOf(changes.status);
            if (newStatus.equals(String.valueOf(changes.committedStatus))) continue;
            final Optional<NamedDatabaseId> nId = databaseManager.committedDatabaseForElementId(node.getKey());
            if (nId.isPresent()) {
                effects.add(() -> handleStatusChange(newStatus, nId.get()));
            } else {
                log.warn("No committed database for the status change of node '%s'.", node.getKey());
            }
        }
        for (final NodeChanges changes : nodes.values()) {
            if (!changes.labels.contains(TopologyGraphDbmsModel.DELETED_DATABASE_LABEL.name())) continue;
            final String name = changes.name;
            if (name == null || gdbsToIgnore.contains(name)) continue;
            final Optional<NamedDatabaseId> nId = getNamedDatabaseIdForName(name);
            if (nId.isPresent()) {
                effects.add(() -> {
                    log.info("Dropping database: '%s'.", name);
                    databaseManager.dropDatabase(nId.get());
                });
            } else {
                // Nothing runs under the name, but the drop's record of its files is closed all the same.
                log.warn("Database '%s' was not found.", name);
                effects.add(() -> databaseManager.completePendingDrop(name));
            }
        }
        return effects;
    }

    /**
     * Carries out, after the transaction has been committed, the start, stop or drop recognised
     * before commit, then creates and starts each database the transaction created.
     *
     * @param txData         the changes that were committed in this transaction
     * @param state          the object returned by {@link #beforeCommit}
     * @param systemDatabase the underlying database service
     */
    @Override
    public void afterCommit(
            final TransactionData txData, final Object state, final GraphDatabaseService systemDatabase) {
        if (!(state instanceof Planned planned)) return;
        try {
            // A replaced database is dropped before its successor of the same name is created.
            planned.effects().forEach(Runnable::run);
            planned.created().forEach(this::createAndStart);
            // The manager can report a start failure through its state service instead of throwing:
            // the line says the administration committed, not that the target database is healthy.
            written(state, org.dozerdb.security.SecurityEvidenceLog.COMMITTED, null);
        } catch (RuntimeException failure) {
            written(state, org.dozerdb.security.SecurityEvidenceLog.FAILED, "EFFECTS_POSSIBLE");
            throw failure;
        }
    }

    /**
     * The databases this transaction creates, other than the system and default databases.
     *
     * @param txData the changes that will be committed in this transaction
     * @param nodes  the changes of each node in this transaction
     * @return the created databases, in the order the transaction reports them
     */
    private List<Created> createdDatabases(final TransactionData txData, final Map<String, NodeChanges> nodes) {
        final var created = new ArrayList<Created>();
        for (final Node node : txData.createdNodes()) {
            final NodeChanges changes = nodes.get(node.getElementId());
            if (changes == null || !changes.labels.contains(TopologyGraphDbmsModel.DATABASE_LABEL.name())) continue;
            if (changes.name == null || gdbsToIgnore.contains(changes.name)) continue;
            // A later command of the same transaction may have stopped it already.
            created.add(new Created(
                    changes.name,
                    TopologyGraphDbmsModel.DatabaseStatus.ONLINE.statusName().equals(String.valueOf(changes.status))));
        }
        return created;
    }

    /**
     * Creates a database whose node has been committed, and starts it unless it was created stopped;
     * it is listed only after that commit.
     *
     * @param created the created database
     */
    private void createAndStart(final Created created) {
        final Optional<NamedDatabaseId> nId = getNamedDatabaseIdForName(created.name());
        if (nId.isPresent()) {
            databaseManager.createDatabase(nId.get());
            if (created.start()) databaseManager.startDatabase(nId.get());
            log.info("Created database: '%s', started: %s.", created.name(), created.start());
        } else {
            log.error("NamedDatabaseId for name '%s' was not found.", created.name());
        }
    }

    /**
     * Handles a status change for a database by starting or stopping it as appropriate.
     *
     * @param newStatus       the new status value ("online" or "offline")
     * @param namedDatabaseId the ID of the database whose status changed
     */
    private void handleStatusChange(final String newStatus, final NamedDatabaseId namedDatabaseId) {
        switch (newStatus) {
            case "online" -> {
                log.info("Starting database: '%s'.", namedDatabaseId.name());
                databaseManager.startDatabase(namedDatabaseId);
            }
            case "offline" -> {
                log.info("Stopping database: '%s'.", namedDatabaseId.name());
                databaseManager.stopDatabase(namedDatabaseId);
            }
            default -> log.warn("Unknown status: '%s' for database: '%s'.", newStatus, namedDatabaseId.name());
        }
    }
}
