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

import static org.neo4j.dbms.systemgraph.TopologyGraphDbmsModel.DELETED_DATABASE_LABEL;
import static org.neo4j.kernel.database.NamedDatabaseId.NAMED_SYSTEM_DATABASE_ID;
import static org.neo4j.kernel.database.NamedDatabaseId.SYSTEM_DATABASE_NAME;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import org.dozerdb.security.SecurityEvidenceLog;
import org.neo4j.configuration.Config;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.configuration.SettingImpl;
import org.neo4j.configuration.ssl.SslPolicyConfig;
import org.neo4j.graphdb.Label;
import org.neo4j.graphdb.Node;
import org.neo4j.graphdb.Transaction;
import org.neo4j.graphdb.config.Setting;
import org.neo4j.io.fs.FileSystemAbstraction;
import org.neo4j.io.fs.FileUtils;
import org.neo4j.io.layout.DatabaseLayout;
import org.neo4j.io.layout.Neo4jLayout;

/**
 * The stores of dropped databases, so that none is ever opened again under its name.
 *
 * <p>A database's store is found by the database's name. {@code DROP DATABASE} deletes the store only after its
 * system transaction has committed, so a server that stops in between, or a deletion that fails, leaves the store
 * of a database that no longer exists where a database created later under that name would open it. The drop
 * therefore gives its {@code DeletedDatabase} node, in the transaction that removes the database, an identifier of
 * the store deletion it still owes ({@link #STORE_DELETION_PROPERTY}). Once the files are gone the identifier is
 * added, in a transaction of its own, to the completed deletions of the {@linkplain #LEDGER_LABEL ledger node}.
 * A deletion is pending while the ledger does not hold its identifier, and while one is pending no database is
 * opened under that name: the pending deletion is carried out first, at startup and before a database of that
 * name is created, and if it cannot be, the name stays closed.</p>
 *
 * <p>Completion is written to the one ledger node, created at startup, because it is recorded while the dropping
 * transaction still holds its locks (the kernel calls after-commit listeners before it releases them): on its
 * {@code DeletedDatabase} node, and on the identifiers of the nodes it deleted, which a node created now could be
 * given. Setting a property of a node that transaction never touched needs none of them. Each start folds the
 * completed deletions back into their records, so the ledger stays small.</p>
 *
 * <p>A record without the property was written by an earlier release, whose drops deleted the store before they
 * committed; it says nothing about files and is never acted on, so a database since created under such a name
 * keeps its store. A store directory that no record names is opened as before: a database can be created over
 * files an operator put there.</p>
 */
public final class DroppedStores {
    /** On a {@code DeletedDatabase} node: the identifier of the deletion of the dropped database's files. */
    public static final String STORE_DELETION_PROPERTY = "dozerdb_store_deletion";

    /** The one node that lists, in {@link #COMPLETED_PROPERTY}, the deletions that have been carried out. */
    public static final Label LEDGER_LABEL = Label.label("DozerDbDroppedStores");

    public static final String COMPLETED_PROPERTY = "completed_store_deletions";

    /** The origin of the security log entries: the server completing a committed drop, no user. */
    public static final String ORIGIN = "local-recovery";

    public static final String ACTION_DELETION = "DROPPED_STORE_DELETION";
    public static final String ACTION_OPEN = "DROPPED_STORE_OPEN";
    public static final String REASON_DROP_COMMITTED = "DROP_COMMITTED";
    public static final String REASON_EFFECTS_POSSIBLE = "EFFECTS_POSSIBLE";
    public static final String REASON_STORE_REMAINS = "DROPPED_STORE_REMAINS";
    public static final String REASON_RECORD_UNREADABLE = "DROPPED_STORES_UNREADABLE";

    /** A drop refused, before or after its commit, because a link would make it reach files not its own. */
    public static final String REASON_DIRECTORY_LINKED = "DATABASE_DIRECTORY_LINKED";

    /** The server's handling of a dropped database's directory that is a link. */
    public static final String ACTION_LINK = "DROPPED_STORE_LINK";

    /** A linked transaction-log or script directory: the link was removed and what it points to was kept. */
    public static final String REASON_LINK_REMOVED = "LINK_REMOVED_TARGET_KEPT";

    /** A store directory linked to a directory of its own outside the databases directory: that was deleted. */
    public static final String REASON_LINK_TARGET_DELETED = "LINK_TARGET_DELETED";

    /**
     * A drop that would reach files that are not the dropped database's alone: its store directory is a link to
     * another database's store or transaction-log directory, into the databases or dumps directory, or to a
     * directory that is or holds one of the server's directories; or, when it asks for a dump, its
     * transaction-log directory is a link, which the dump writer does not follow.
     */
    public static final class LinkedDirectoryException extends IOException {
        private final boolean store;

        LinkedDirectoryException(final String message, final boolean store) {
            super(message);
            this.store = store;
        }

        /** Whether the store directory is the link; otherwise the transaction-log directory is. */
        public boolean store() {
            return store;
        }
    }

    private static final Label DATABASE_LABEL = Label.label("Database");
    private static final String NAME_PROPERTY = "name";
    private static final String TIMESTAMP_PROPERTY = "timestamp";

    private final DatabaseRepository<StandaloneDatabaseContext> databaseRepository;
    private final FileSystemAbstraction fileSystem;
    private final Neo4jLayout layout;
    private final SecurityEvidenceLog evidenceLog;
    private final Config config;

    /** With the default directories of the layout's home. */
    public DroppedStores(
            final DatabaseRepository<StandaloneDatabaseContext> databaseRepository,
            final FileSystemAbstraction fileSystem,
            final Neo4jLayout layout,
            final SecurityEvidenceLog evidenceLog) {
        this(
                databaseRepository,
                fileSystem,
                layout,
                evidenceLog,
                Config.defaults(GraphDatabaseSettings.neo4j_home, layout.homeDirectory()));
    }

    /**
     * @param config the server's configuration, which names the server's directories a drop never deletes into
     *               ({@link #protectedPaths})
     */
    public DroppedStores(
            final DatabaseRepository<StandaloneDatabaseContext> databaseRepository,
            final FileSystemAbstraction fileSystem,
            final Neo4jLayout layout,
            final SecurityEvidenceLog evidenceLog,
            final Config config) {
        this.databaseRepository = databaseRepository;
        this.fileSystem = fileSystem;
        this.layout = layout;
        this.evidenceLog = evidenceLog;
        this.config = config;
    }

    /**
     * The names of the dropped databases whose files are not known to be deleted, read from the committed system
     * graph in a transaction of its own. A failed read propagates: the caller must not open a store it could not
     * check.
     *
     * @return the names, in order
     */
    public Set<String> pending() {
        try (Transaction transaction = system()) {
            return new TreeSet<>(pending(transaction).values());
        }
    }

    /** The pending deletions: the name of the dropped database by deletion identifier. */
    private static Map<String, String> pending(final Transaction transaction) {
        final var deletions = new HashMap<String, String>();
        try (var records = transaction.findNodes(DELETED_DATABASE_LABEL)) {
            while (records.hasNext()) {
                final Node record = records.next();
                if (record.getProperty(STORE_DELETION_PROPERTY, null) instanceof String deletion
                        && record.getProperty(NAME_PROPERTY, null) instanceof String name)
                    deletions.put(deletion, name);
            }
        }
        final Node ledger = ledger(transaction);
        if (ledger != null) completed(ledger).forEach(deletions::remove);
        return deletions;
    }

    /**
     * The dump that a pending deletion of the name still owes: the drop asked for one, and its files are not known
     * to be deleted. Of several, the earliest drop's. A failed read propagates: the caller must not delete files
     * it could not check.
     *
     * @param databaseName the name of the dropped database
     * @return the request, or empty if no pending deletion of the name asks for a dump
     */
    public Optional<DroppedStoreDumps.Request> pendingDump(final String databaseName) {
        try (Transaction transaction = system()) {
            final Map<String, String> pending = pending(transaction);
            DroppedStoreDumps.Request earliest = null;
            try (var records = transaction.findNodes(DELETED_DATABASE_LABEL)) {
                while (records.hasNext()) {
                    final Node record = records.next();
                    if (!(record.getProperty(STORE_DELETION_PROPERTY, null) instanceof String deletion)
                            || !databaseName.equals(pending.get(deletion))
                            || !Boolean.TRUE.equals(record.getProperty(DroppedStoreDumps.DUMP_PROPERTY, null)))
                        continue;
                    final long droppedAt =
                            record.getProperty(TIMESTAMP_PROPERTY, null) instanceof Long time ? time : 0L;
                    if (earliest == null || droppedAt < earliest.droppedAt())
                        earliest = new DroppedStoreDumps.Request(deletion, droppedAt);
                }
            }
            return Optional.ofNullable(earliest);
        }
    }

    private static Node ledger(final Transaction transaction) {
        try (var ledgers = transaction.findNodes(LEDGER_LABEL)) {
            return ledgers.hasNext() ? ledgers.next() : null;
        }
    }

    private static Set<String> completed(final Node ledger) {
        return ledger.getProperty(COMPLETED_PROPERTY, null) instanceof String[] completed
                ? new TreeSet<>(List.of(completed))
                : new TreeSet<>();
    }

    /**
     * Prepares the record for this run of the server, outside any other transaction: creates the ledger node if
     * the installation has none, and removes each completed deletion from its record and from the ledger.
     */
    public void prepare() {
        try (Transaction transaction = system()) {
            Node ledger = ledger(transaction);
            if (ledger == null) {
                ledger = transaction.createNode(LEDGER_LABEL);
                ledger.setProperty(COMPLETED_PROPERTY, new String[0]);
            }
            final Set<String> completed = completed(ledger);
            if (!completed.isEmpty()) {
                try (var records = transaction.findNodes(DELETED_DATABASE_LABEL)) {
                    while (records.hasNext()) {
                        final Node record = records.next();
                        if (record.getProperty(STORE_DELETION_PROPERTY, null) instanceof String deletion
                                && completed.contains(deletion)) record.removeProperty(STORE_DELETION_PROPERTY);
                    }
                }
                ledger.setProperty(COMPLETED_PROPERTY, new String[0]);
            }
            transaction.commit();
        }
    }

    /**
     * Deletes what is left of a dropped database's files: its store, its transaction logs and its scripts.
     *
     * <p>As in Neo4j, a store directory that is a link to a directory of the database's own outside the databases
     * directory is deleted where it points, since Neo4j's layout resolves it there; a link that would reach files
     * not the database's alone is refused ({@link #requireStoreReach}). A transaction-log or script directory that
     * is a link is removed as a link, as Neo4j's deletion does, and what it points to is kept.</p>
     *
     * @param databaseName the name of the dropped database
     * @throws LinkedDirectoryException if the store directory is a link that reaches files not the database's
     *                                  alone; nothing is deleted
     * @throws IOException              if the name does not name one database's directory, or a file cannot be
     *                                  deleted
     */
    public void delete(final String databaseName) throws IOException {
        delete(databaseName, others(databaseName));
    }

    void delete(final String databaseName, final Collection<String> others) throws IOException {
        final DatabaseLayout databaseLayout = layoutOf(layout, databaseName);
        final String name = databaseLayout.getDatabaseName();
        final Path store = databaseLayout.databaseDirectory();
        requireStoreReach(layout, config, name, store, others);
        final Path own = layout.databasesDirectory().resolve(name);
        if (!isOwnStore(store, own) && fileSystem.fileExists(store)) fileSystem.deleteRecursively(store);
        for (final Path path :
                List.of(own, databaseLayout.getTransactionLogsDirectory(), databaseLayout.getScriptDirectory())) {
            if (isLink(path)) Files.delete(path);
            else if (fileSystem.fileExists(path)) fileSystem.deleteRecursively(path);
        }
    }

    /**
     * Requires, before anything of a dropped database is dumped, removed or deleted, that deleting its store
     * reaches only its own files ({@link #requireStoreReach}): the store directory its layout names now and, when
     * the database is registered, the one its own drop deletes, which its layout named when it was opened.
     *
     * @param databaseName the name of the dropped database
     * @param opened       the layout of the registered database, if it is registered
     * @throws LinkedDirectoryException if either reaches files that are not the database's alone
     * @throws IOException              if the name does not name one database's directory
     */
    public void requireOwnDirectories(final String databaseName, final Optional<DatabaseLayout> opened)
            throws IOException {
        requireOwnDirectories(databaseName, opened, others(databaseName));
    }

    void requireOwnDirectories(
            final String databaseName, final Optional<DatabaseLayout> opened, final Collection<String> others)
            throws IOException {
        final DatabaseLayout databaseLayout = layoutOf(layout, databaseName);
        final String name = databaseLayout.getDatabaseName();
        requireStoreReach(layout, config, name, databaseLayout.databaseDirectory(), others);
        // A database opened while its store directory was a link keeps where the link pointed then.
        if (opened.isPresent())
            requireStoreReach(layout, config, name, opened.get().databaseDirectory(), others);
    }

    /**
     * Removes the dropped database's transaction-log and script directories that are links, before its files are
     * deleted, and writes to the security log that each was removed and what it points to kept. A link is removed
     * as a link and never followed, a dangling one too.
     *
     * @param databaseName the name of the dropped database
     * @param opened       the layout of the registered database, if it is registered
     * @return the directory outside the databases directory that the deletion deletes because the store directory
     *     is a link to it, if it is one
     * @throws IOException if the name does not name one database's directory, or a link cannot be removed
     */
    public Optional<Path> removeLinks(final String databaseName, final Optional<DatabaseLayout> opened)
            throws IOException {
        final DatabaseLayout databaseLayout = layoutOf(layout, databaseName);
        final String name = databaseLayout.getDatabaseName();
        for (final Path path :
                List.of(databaseLayout.getTransactionLogsDirectory(), databaseLayout.getScriptDirectory())) {
            if (!isLink(path)) continue;
            final String target = linkTarget(path);
            Files.delete(path);
            evidenceLog.server(ORIGIN, ACTION_LINK, name, SecurityEvidenceLog.COMPLETED, REASON_LINK_REMOVED, target);
        }
        final Path own = layout.databasesDirectory().resolve(name);
        final Path store = opened.map(DatabaseLayout::databaseDirectory).orElse(databaseLayout.databaseDirectory());
        if (!isOwnStore(store, own)) return Optional.of(store);
        final Path now = databaseLayout.databaseDirectory();
        return isOwnStore(now, own) ? Optional.empty() : Optional.of(now);
    }

    /**
     * Deletes, after the database's own drop and {@link #delete}, the directory outside the databases directory
     * that the store directory was a link to ({@link #removeLinks}), as Neo4j deletes it, if it is still there,
     * and writes to the security log that it was deleted, naming it. The database's own drop removes only the link
     * when it opened the store directory before the link was made.
     *
     * @param databaseName the name of the dropped database
     * @param target       the directory the store directory was a link to
     * @throws LinkedDirectoryException if deleting it would reach files not the database's alone; it is kept
     * @throws IOException              if it cannot be deleted
     */
    public void deleteLinkedStore(final String databaseName, final Path target) throws IOException {
        deleteLinkedStore(databaseName, target, others(databaseName));
    }

    void deleteLinkedStore(final String databaseName, final Path target, final Collection<String> others)
            throws IOException {
        final String name = layoutOf(layout, databaseName).getDatabaseName();
        requireStoreReach(layout, config, name, target, others);
        if (fileSystem.fileExists(target)) fileSystem.deleteRecursively(target);
        evidenceLog.server(
                ORIGIN,
                ACTION_LINK,
                name,
                SecurityEvidenceLog.COMPLETED,
                REASON_LINK_TARGET_DELETED,
                target.toString());
    }

    /**
     * The layout of a dropped database's name, which must name one directory of the databases directory, never
     * the system database's and never a path. The name comes from the system graph; the layout normalises it, so
     * the comparison does too. The check is on the name, before links are resolved; where the store directory
     * leads is {@link #requireStoreReach}'s.
     *
     * @throws IOException if the name is the system database's or does not name one database's directory
     */
    static DatabaseLayout layoutOf(final Neo4jLayout layout, final String databaseName) throws IOException {
        final DatabaseLayout databaseLayout = layout.databaseLayout(databaseName);
        final Path own = layout.databasesDirectory().resolve(databaseLayout.getDatabaseName());
        if (SYSTEM_DATABASE_NAME.equals(databaseLayout.getDatabaseName())
                || !own.normalize().equals(own)
                || !layout.databasesDirectory().equals(own.getParent()))
            throw new IOException("Not the directory of a dropped database");
        return databaseLayout;
    }

    /**
     * Requires that deleting a dropped database's store directory reaches only the database's own files.
     *
     * <p>Neo4j's layout resolves a store directory that is a symbolic link to where it points, and Neo4j deletes it
     * there. That is allowed for a directory of the database's own outside every server directory. A store
     * directory that resolves anywhere else is refused: to a directory that is, holds or lies in one of the
     * {@linkplain #protectedPaths protected server paths} (anything in the data directory but the database's own
     * store directory among them), or one that is, holds or lies in another database's store or transaction-log
     * directory. A {@linkplain #hostDirectories host directory} is narrower: the store may lie in it, and may not
     * be it or hold it.</p>
     *
     * @param layout the server's layout
     * @param config the current server configuration, read at each call
     * @param name   the normalised name of the dropped database
     * @param store  the store directory the drop deletes, as the layout resolves it
     * @param others the names of the other databases, listed or dropped and not yet deleted
     * @throws LinkedDirectoryException if it is refused
     */
    static void requireStoreReach(
            final Neo4jLayout layout,
            final Config config,
            final String name,
            final Path store,
            final Collection<String> others)
            throws LinkedDirectoryException {
        final Path own = layout.databasesDirectory().resolve(name);
        final var external = new LinkedHashSet<>(List.of(store, FileUtils.getCanonicalFile(store)));
        // A database opened before its store was moved can still name its ordinary directory. Only the
        // external locations must be disjoint from the protected paths; the ordinary one is inside data.
        external.removeIf(path -> isOwnStore(path, own));
        if (external.isEmpty()) return;
        for (final Path directory : protectedPaths(layout, config)) {
            if (overlaps(external, directory)) throw shared();
        }
        for (final Path directory : hostDirectories(config)) {
            if (external.stream().anyMatch(directory::startsWith)) throw shared();
        }
        for (final String other : others) {
            if (other.equals(name)) continue;
            final DatabaseLayout otherLayout = layout.databaseLayout(other);
            for (final Path directory : List.of(
                    otherLayout.databaseDirectory(),
                    FileUtils.getCanonicalFile(otherLayout.getTransactionLogsDirectory()))) {
                if (overlaps(external, directory)) throw shared();
            }
        }
    }

    private static boolean overlaps(final Set<Path> stores, final Path directory) {
        return stores.stream().anyMatch(store -> store.startsWith(directory) || directory.startsWith(store));
    }

    /**
     * Current targets of the layout and of every path the configuration names. The layout keeps the directories
     * opened at startup. Configuration values keep their pathnames, so a link in one may now lead somewhere else,
     * and a dynamic setting can change while the server runs.
     *
     * <p>Every declared setting whose value is a path, or a list of paths, is included, whichever module or
     * settings group declares it (a TLS policy's, an OIDC provider's CA bundle), so a setting added later is
     * protected without being named here. The one exception is a {@linkplain #hostDirectories host directory}.</p>
     *
     * @param layout the server's layout
     * @param config the current server configuration
     * @return the directories and files a drop never deletes, and the entries of the links that lead to them
     */
    static List<Path> protectedPaths(final Neo4jLayout layout, final Config config) {
        final var paths = new ArrayList<Path>(List.of(
                layout.homeDirectory(),
                layout.dataDirectory(),
                layout.databasesDirectory(),
                layout.transactionLogsRootDirectory(),
                layout.scriptRootDirectory(),
                config.get(GraphDatabaseSettings.neo4j_home).resolve("certificates")));
        for (final Setting<Object> setting : config.getDeclaredSettings().values()) {
            if (!isHostDefault(config, setting)) paths.addAll(pathsOf(config.get(setting)));
        }
        // A private key usually has a directory of its own, which holds nothing a drop may delete.
        for (final var policy : config.getGroups(SslPolicyConfig.class).values()) {
            final Path key = config.get(policy.private_key);
            if (key != null && key.getParent() != null) paths.add(key.getParent());
        }
        final var protectedPaths = new LinkedHashSet<Path>();
        for (final Path path : paths) {
            protectedPaths.add(FileUtils.getCanonicalFile(path));
            // Removing a link named by a setting also breaks the configured path, even if its target survives.
            for (Path entry = path; entry.getParent() != null; entry = entry.getParent()) {
                if (Files.isSymbolicLink(entry))
                    protectedPaths.add(
                            FileUtils.getCanonicalFile(entry.getParent()).resolve(entry.getFileName()));
            }
        }
        return List.copyOf(protectedPaths);
    }

    /**
     * Current targets of the directories the server uses and shares with other programs on the host: a path
     * setting left at a built-in absolute default, such as a plugin's that defaults to the system temporary
     * directory. Neo4j 5.26 declares no such default but the home, which the layout protects in full. A drop
     * never deletes such a directory or one that holds it. A store directory inside it is not refused for that,
     * since the directory is not the server's own.
     *
     * @param config the current server configuration
     * @return the host directories
     */
    static List<Path> hostDirectories(final Config config) {
        final var directories = new LinkedHashSet<Path>();
        for (final Setting<Object> setting : config.getDeclaredSettings().values()) {
            if (!isHostDefault(config, setting)) continue;
            for (final Path path : pathsOf(config.get(setting))) directories.add(FileUtils.getCanonicalFile(path));
        }
        return List.copyOf(directories);
    }

    /** Whether the setting was left at an absolute default that it declares itself. */
    private static boolean isHostDefault(final Config config, final Setting<?> setting) {
        return !config.isExplicitlySet(setting)
                && setting instanceof SettingImpl<?> declared
                && declared.defaultValue() instanceof Path builtIn
                && builtIn.isAbsolute()
                && builtIn.equals(config.get(setting));
    }

    private static List<Path> pathsOf(final Object value) {
        if (value instanceof Path path) return List.of(path);
        if (value instanceof Collection<?> values)
            return values.stream()
                    .filter(Path.class::isInstance)
                    .map(Path.class::cast)
                    .toList();
        return List.of();
    }

    /**
     * Whether the store directory a drop deletes is the database's own, {@code <databases directory>/<name>}: the
     * same path, or, on a file system that ignores case, the same directory under a name that differs only in
     * case.
     */
    static boolean isOwnStore(final Path store, final Path own) {
        if (store.equals(own)) return true;
        try {
            return Files.exists(store)
                    && Files.exists(own, LinkOption.NOFOLLOW_LINKS)
                    && !isLink(own)
                    && Files.isSameFile(store, own);
        } catch (IOException unreadable) {
            return false;
        }
    }

    private static LinkedDirectoryException shared() {
        return new LinkedDirectoryException(
                "The store directory is a link to files that are not the database's alone", true);
    }

    /**
     * Requires, before a drop that asks for a dump writes it, that the transaction-log directory is not a link:
     * the dump writer, like {@code neo4j-admin database dump}, does not follow one.
     *
     * @throws LinkedDirectoryException if it is a link
     */
    static void requireLogsUnlinked(final DatabaseLayout databaseLayout) throws LinkedDirectoryException {
        try {
            if (!isLink(databaseLayout.getTransactionLogsDirectory())) return;
        } catch (IOException unreadable) {
            // Fail closed: a directory whose real path cannot be read is not dumped.
        }
        throw new LinkedDirectoryException("The transaction-log directory is a link", false);
    }

    /**
     * Whether a directory is a link: a symbolic link, dangling or not, or a directory whose real path is not its
     * own path, such as a Windows directory junction. A real path that differs only in the case of the name, in
     * the same parent directory, is the directory itself on a file system that ignores case.
     */
    static boolean isLink(final Path directory) throws IOException {
        if (Files.isSymbolicLink(directory)) return true;
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) return false;
        final Path path = directory.toAbsolutePath();
        final Path real = directory.toRealPath();
        if (real.equals(path)) return false;
        return path.getParent() == null
                || real.getParent() == null
                || !Files.isSameFile(real.getParent(), path.getParent())
                || !real.getFileName()
                        .toString()
                        .equalsIgnoreCase(path.getFileName().toString());
    }

    /** Where a link points, for the security log: its real path, or its recorded target if it dangles. */
    private static String linkTarget(final Path link) {
        try {
            return link.toRealPath().toString();
        } catch (IOException dangling) {
            try {
                return Files.readSymbolicLink(link).toString();
            } catch (IOException | UnsupportedOperationException unreadable) {
                return "unknown";
            }
        }
    }

    /**
     * The names of the databases a drop must not reach: those listed in the system graph and those dropped whose
     * files are not known to be deleted, read in the given transaction of the system database.
     *
     * @param transaction a transaction of the system database
     */
    public static Set<String> knownDatabases(final Transaction transaction) {
        // The listed databases first, then the pending deletions: a drop that commits in between deletes its
        // database node and records its deletion in one transaction, so the later read finds the name.
        final var names = new TreeSet<String>();
        try (var databases = transaction.findNodes(DATABASE_LABEL)) {
            while (databases.hasNext()) {
                final Node database = databases.next();
                try {
                    if (database.getProperty(NAME_PROPERTY, null) instanceof String name) names.add(name);
                } catch (org.neo4j.graphdb.NotFoundException unreadable) {
                    // A drop is deleting it while this transaction reads (reads take no locks): the pending deletion
                    // read next names it once that drop's records are applied, and a database being removed is not
                    // one whose files a link could still lead into for long.
                }
            }
        }
        names.addAll(pending(transaction).values());
        return names;
    }

    /**
     * Requires, before a drop commits, that the drop can be carried out without reaching files that are not the
     * database's alone, and, when it asks for a dump, that the dump can be written
     * ({@link DroppedStoreDumps#requireDestination}).
     *
     * @param config       the server's configuration
     * @param databaseName the name of the database to drop
     * @param dump         whether the drop asks for a dump
     * @param transaction  the command's transaction of the system database
     * @throws LinkedDirectoryException if a link would make the drop reach files not the database's alone
     * @throws IOException              if the dump cannot be written
     */
    public static void requireBeforeCommit(
            final Config config, final String databaseName, final boolean dump, final Transaction transaction)
            throws IOException {
        final Set<String> others = knownDatabases(transaction);
        if (dump) {
            DroppedStoreDumps.requireDestination(config, databaseName, others);
            return;
        }
        final Neo4jLayout layout = Neo4jLayout.of(config);
        final DatabaseLayout databaseLayout = layout.databaseLayout(databaseName);
        requireStoreReach(layout, config, databaseLayout.getDatabaseName(), databaseLayout.databaseDirectory(), others);
    }

    /** The security log's action for a refusal before the commit. */
    public static String refusalAction(final boolean dump) {
        return dump ? DroppedStoreDumps.ACTION_DUMP : ACTION_DELETION;
    }

    /** The names of the other databases, listed, registered or dropped and not yet deleted. */
    private Set<String> others(final String databaseName) {
        final var names = new TreeSet<String>();
        databaseRepository.registeredDatabases().keySet().forEach(id -> names.add(id.name()));
        try (Transaction transaction = system()) {
            names.addAll(knownDatabases(transaction));
        }
        names.remove(layout.databaseLayout(databaseName).getDatabaseName());
        return names;
    }

    /**
     * Records, in a transaction of its own, that the files of every database dropped under the name are deleted.
     *
     * @param databaseName the name of the dropped database
     */
    public void completed(final String databaseName) {
        try (Transaction transaction = system()) {
            final var deletions = new TreeSet<String>();
            for (final var deletion : pending(transaction).entrySet()) {
                if (databaseName.equals(deletion.getValue())) deletions.add(deletion.getKey());
            }
            if (deletions.isEmpty()) return;
            final Node ledger = ledger(transaction);
            // Every start creates the ledger before a drop can run; without it the deletion stays pending.
            if (ledger == null) throw new IllegalStateException("The record of dropped stores is not prepared");
            deletions.addAll(completed(ledger));
            ledger.setProperty(COMPLETED_PROPERTY, deletions.toArray(String[]::new));
            transaction.commit();
        }
    }

    /** Writes one security log entry of the server's own handling of a dropped store. */
    public void logged(final String action, final String databaseName, final String outcome, final String reason) {
        evidenceLog.server(ORIGIN, action, databaseName, outcome, reason);
    }

    private Transaction system() {
        return databaseRepository
                .getDatabaseContext(NAMED_SYSTEM_DATABASE_ID)
                .orElseThrow(() -> new IllegalStateException("The system database is not available"))
                .databaseFacade()
                .beginTx();
    }
}
