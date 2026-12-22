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

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardOpenOption.WRITE;

import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Collection;
import java.util.Optional;
import java.util.Set;
import org.neo4j.commandline.dbms.LockChecker;
import org.neo4j.configuration.Config;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.dbms.archive.DumpFormatSelector;
import org.neo4j.dbms.archive.Dumper;
import org.neo4j.io.fs.FileSystemAbstraction;
import org.neo4j.io.fs.FileUtils;
import org.neo4j.io.layout.DatabaseLayout;
import org.neo4j.io.layout.Neo4jLayout;
import org.neo4j.kernel.recovery.Recovery;
import org.neo4j.memory.EmptyMemoryTracker;

/**
 * The dumps that {@code DROP DATABASE ... DUMP DATA} asks for: the dropped database's store and transaction logs,
 * written before they are deleted, in the archive format of {@code neo4j-admin database dump} and with the same
 * writer, so that {@code neo4j-admin database load} reads them.
 *
 * <p>The drop marks its {@code DeletedDatabase} node with {@link #DUMP_PROPERTY} in the transaction that removes
 * the database. The dump is written after that transaction has committed and the database has stopped, to
 * {@code <dumps root>/<name>-<time of the drop, UTC>-<identifier>/<name>.dump}; the dumps root is
 * {@code server.directories.dumps.root}. The files are deleted only once that archive exists. It is written under
 * another name and renamed when it is whole, so an archive of that name is always a complete dump: an attempt
 * that is interrupted leaves no archive, and the next one, at the next start or before the name is used again,
 * writes it. Each drop has a directory of its own, so no dump replaces an earlier one.</p>
 *
 * <p>A store that was not closed cleanly is not dumped, as {@code neo4j-admin database dump} does not dump one;
 * its files are kept. So are transaction logs whose store directory is gone, and the files of a database whose
 * store or transaction-log directory is a symbolic link, which can point to another database's files.</p>
 */
public final class DroppedStoreDumps {
    /** On a {@code DeletedDatabase} node: {@code true} when the drop asked for a dump of the files it deletes. */
    public static final String DUMP_PROPERTY = "dozerdb_store_dump";

    public static final String ACTION_DUMP = "DROPPED_STORE_DUMP";
    public static final String REASON_NOT_WRITTEN = "DUMP_NOT_WRITTEN";
    public static final String REASON_DESTINATION_UNUSABLE = "DUMPS_DIRECTORY_UNUSABLE";
    public static final String REASON_NO_STORE = "NO_STORE_FILES";
    public static final String REASON_NO_SPACE = "DUMPS_DIRECTORY_FULL";
    public static final String REASON_DIRECTORY_LINKED = DroppedStores.REASON_DIRECTORY_LINKED;

    private static final String ARCHIVE_SUFFIX = Dumper.DUMP_EXTENSION;
    private static final String PARTIAL_SUFFIX = ".partial";
    private static final Set<PosixFilePermission> DIRECTORY_PERMISSIONS = PosixFilePermissions.fromString("rwx------");
    private static final Set<PosixFilePermission> ARCHIVE_PERMISSIONS = PosixFilePermissions.fromString("rw-------");
    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    /**
     * A dump a committed drop still owes.
     *
     * @param deletion  the identifier of the drop's store deletion
     * @param droppedAt when the drop ran, in milliseconds since the epoch
     */
    public record Request(String deletion, long droppedAt) {}

    private final FileSystemAbstraction fileSystem;
    private final Neo4jLayout layout;
    private final Config config;

    public DroppedStoreDumps(final FileSystemAbstraction fileSystem, final Neo4jLayout layout, final Config config) {
        this.fileSystem = fileSystem;
        this.layout = layout;
        this.config = config;
    }

    /**
     * Checks, before a drop that asks for a dump commits, that the dump can be written: requires that deleting
     * the store reaches only the database's own files ({@code DroppedStores.requireStoreReach}) and that the
     * transaction-log directory is not a link, which the dump writer does not follow (the dump would fail after
     * the commit and leave the name closed), creates the dumps directory if it is missing (owner-only on POSIX),
     * requires a writable directory, and requires free space there of at least the size of the database's store
     * and transaction logs. The space is an estimate, as in Community's own dump
     * before a migration: the archive is compressed and usually smaller, and space used up between this check and
     * the dump still fails the dump after the commit, which then keeps the files. The checks after the commit stay:
     * a directory replaced by a link after this check is refused there.
     *
     * @param config       the server's configuration
     * @param databaseName the normalised name of the database to drop
     * @param others       the names of the other databases, listed or dropped and not yet deleted
     * @throws DroppedStores.LinkedDirectoryException if the store directory is a link that reaches files not the
     *                                                database's alone, or the transaction-log directory is a link
     * @throws NotEnoughSpaceException                if the dumps directory has less free space than the estimate
     * @throws IOException                            if the dumps directory cannot be created or written to
     */
    public static void requireDestination(
            final Config config, final String databaseName, final Collection<String> others) throws IOException {
        requireDestination(config, databaseName, others, directory -> Files.getFileStore(directory)
                .getUsableSpace());
    }

    static void requireDestination(
            final Config config,
            final String databaseName,
            final Collection<String> others,
            final UsableSpace usableSpace)
            throws IOException {
        final Neo4jLayout layout = Neo4jLayout.of(config);
        final DatabaseLayout databaseLayout = layout.databaseLayout(databaseName);
        final Path root = config.get(GraphDatabaseSettings.database_dumps_root_path);
        DroppedStores.requireStoreReach(
                layout, config, databaseLayout.getDatabaseName(), databaseLayout.databaseDirectory(), others);
        DroppedStores.requireLogsUnlinked(databaseLayout);
        if (!Files.isDirectory(root)) {
            Files.createDirectories(root);
            ownerOnly(root, DIRECTORY_PERMISSIONS);
        }
        if (!Files.isDirectory(root) || !Files.isWritable(root))
            throw new IOException("The dumps directory is not a writable directory");
        final long needed = storeSize(layout, databaseName);
        final long available = usableSpace.of(root);
        if (available < needed)
            throw new NotEnoughSpaceException(
                    "The dumps directory has " + available + " bytes free and the dump is estimated to need " + needed);
    }

    /** The free space of a directory's file store, in bytes. */
    interface UsableSpace {
        long of(Path directory) throws IOException;
    }

    /** The dumps directory has less free space than the dump is estimated to need. */
    public static final class NotEnoughSpaceException extends IOException {
        NotEnoughSpaceException(final String message) {
            super(message);
        }
    }

    /**
     * The security log's reason for refusing, before it commits, a drop whose dump the dumps directory cannot take.
     *
     * @param unusable the failure of {@link #requireDestination(Config, String, Collection)}
     */
    public static String refusalReason(final IOException unusable) {
        if (unusable instanceof DroppedStores.LinkedDirectoryException) return DroppedStores.REASON_DIRECTORY_LINKED;
        return unusable instanceof NotEnoughSpaceException ? REASON_NO_SPACE : REASON_DESTINATION_UNUSABLE;
    }

    /**
     * The message of that refusal: the database, the clause, and why; for the dumps directory, the setting that
     * names it.
     *
     * @param databaseName the normalised name of the database whose drop is refused
     * @param unusable     the failure of {@link #requireDestination(Config, String, Collection)}
     */
    public static String refusalMessage(final String databaseName, final IOException unusable) {
        if (unusable instanceof DroppedStores.LinkedDirectoryException linked && linked.store())
            return "Failed to delete the specified database '" + databaseName + "': its store directory is a"
                    + " symbolic link to files that are not the database's alone (another database's, or a directory"
                    + " of the server), which the drop would delete. The database is kept.";
        final String refused = "Failed to delete the specified database '" + databaseName
                + "': the dump that DUMP DATA asks for cannot be written, because ";
        if (unusable instanceof DroppedStores.LinkedDirectoryException)
            return refused + "the database's transaction-log directory is a symbolic link, which the dump does not"
                    + " follow. The database is kept.";
        final String why = unusable instanceof NotEnoughSpaceException
                ? "has less free space than the database's store and transaction logs take"
                : "cannot be created or is not a writable directory";
        return refused + "the dumps directory (" + GraphDatabaseSettings.database_dumps_root_path.name() + ") " + why
                + ". The database is kept.";
    }

    /**
     * Writes the dump of a dropped database's files, unless an earlier attempt for the same drop already did.
     * The database must be stopped. The drop's directory is owner-only and the archive readable and writable by
     * its owner only, on POSIX. A failed attempt leaves no partial archive. The archive's name and directory are
     * forced to disk before this returns, so they outlast a power loss that the deletion which follows outlasts.
     *
     * @param databaseName the name of the dropped database
     * @param request      the drop's request
     * @return the archive, or empty if the database has neither a store directory nor a transaction-log directory:
     *     there is nothing to dump
     * @throws DroppedStores.LinkedDirectoryException if the store directory is a link that reaches files not the
     *     database's alone, or the transaction-log directory is a link; nothing is written and the caller must keep
     *     the files
     * @throws IOException if the dump cannot be written, or the store directory is gone while its transaction logs
     *     remain; the caller must then keep the files
     */
    public Optional<Path> write(final String databaseName, final Request request) throws IOException {
        // As for the deletion: the name must name one database directory, and a linked store directory must reach
        // only the database's own files. The caller checks the other databases' directories before the dump.
        final DatabaseLayout databaseLayout = DroppedStores.layoutOf(layout, databaseName);
        final String name = databaseLayout.getDatabaseName();
        final Path root = config.get(GraphDatabaseSettings.database_dumps_root_path);
        DroppedStores.requireStoreReach(layout, config, name, databaseLayout.databaseDirectory(), Set.of());
        DroppedStores.requireLogsUnlinked(databaseLayout);
        final Path directory = root.resolve(directoryName(name, request));
        if (!root.equals(directory.getParent())) throw new IOException("Not a directory of the dumps directory");
        final Path archive = directory.resolve(name + ARCHIVE_SUFFIX);
        // An archive has this name only when it is whole.
        if (fileSystem.fileExists(archive)) return Optional.of(durable(archive, directory, root));
        if (!fileSystem.fileExists(databaseLayout.databaseDirectory())) {
            // Transaction logs whose store directory was moved away alone are still data the store needs.
            if (fileSystem.fileExists(databaseLayout.getTransactionLogsDirectory()))
                throw new IOException("The store directory is gone but its transaction logs remain");
            return Optional.empty();
        }

        fileSystem.mkdirs(directory);
        ownerOnly(directory, DIRECTORY_PERMISSIONS);
        final Path partial = directory.resolve(name + ARCHIVE_SUFFIX + PARTIAL_SUFFIX);
        if (fileSystem.fileExists(partial)) fileSystem.deleteFile(partial);
        try {
            dump(databaseLayout, partial);
            ownerOnly(partial, ARCHIVE_PERMISSIONS);
            try (var channel = fileSystem.open(partial, Set.of(WRITE))) {
                channel.force(true);
            }
            fileSystem.renameFile(partial, archive, ATOMIC_MOVE);
        } catch (IOException | RuntimeException failure) {
            // A partial archive is never a dump; on a full disk it holds the space the retry needs.
            try {
                if (fileSystem.fileExists(partial)) fileSystem.deleteFile(partial);
            } catch (IOException | RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
        return Optional.of(durable(archive, directory, root));
    }

    private void dump(final DatabaseLayout databaseLayout, final Path output) throws IOException {
        try (Closeable ignored = LockChecker.checkDatabaseLock(databaseLayout)) {
            if (Recovery.isRecoveryRequired(fileSystem, databaseLayout, config, EmptyMemoryTracker.INSTANCE))
                throw new IOException("The store was not closed cleanly and cannot be dumped");
            final String lockFile =
                    databaseLayout.databaseLockFile().getFileName().toString();
            final String quarantineFile =
                    databaseLayout.quarantineFile().getFileName().toString();
            final Dumper dumper = new Dumper(fileSystem);
            // The writer of neo4j-admin database dump, which opens the stream with CREATE_NEW. It closes the stream
            // only once it writes; closed here too, a failure before that (a path it cannot visit) leaks no handle,
            // which on Windows would keep the partial archive from being deleted.
            try (OutputStream out = dumper.openForDump(output)) {
                dumper.dump(
                        databaseLayout.databaseDirectory(),
                        databaseLayout.getTransactionLogsDirectory(),
                        out,
                        DumpFormatSelector.selectFormat(),
                        path -> {
                            final String file = path.getFileName().toString();
                            return file.equals(lockFile) || file.equals(quarantineFile);
                        });
            }
        } catch (IOException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IOException("The store could not be dumped", failure);
        }
    }

    /**
     * Forces the archive's directory entry and its directory's entry in the dumps root to disk (on platforms that
     * can force a directory; on Windows this does nothing), so the deletion that follows never outlasts the dump.
     */
    private static Path durable(final Path archive, final Path directory, final Path root) throws IOException {
        FileUtils.tryForceDirectory(directory);
        FileUtils.tryForceDirectory(root);
        return archive;
    }

    /** Sets the permissions on a file system with POSIX permissions; elsewhere the platform's defaults stay. */
    private static void ownerOnly(final Path path, final Set<PosixFilePermission> permissions) throws IOException {
        final PosixFileAttributeView view = Files.getFileAttributeView(path, PosixFileAttributeView.class);
        if (view != null) view.setPermissions(permissions);
    }

    /** The bytes of the regular files under the database's store and transaction-log directories. */
    private static long storeSize(final Neo4jLayout layout, final String databaseName) throws IOException {
        final DatabaseLayout databaseLayout = layout.databaseLayout(databaseName);
        return sizeOf(databaseLayout.databaseDirectory()) + sizeOf(databaseLayout.getTransactionLogsDirectory());
    }

    /**
     * The bytes of the regular files under a directory; links below it are not followed. A store directory linked
     * to a directory of the database's own is measured there, as the layout resolves it; a linked transaction-log
     * directory never gets here: {@code DroppedStores.requireLogsUnlinked} refuses it first.
     */
    private static long sizeOf(final Path directory) throws IOException {
        if (!Files.isDirectory(directory)) return 0;
        final Path real;
        try {
            real = directory.toRealPath();
        } catch (NoSuchFileException gone) {
            return 0;
        }
        final RegularFileBytes bytes = new RegularFileBytes();
        Files.walkFileTree(real, bytes);
        return bytes.total();
    }

    /**
     * Counts the bytes of the regular files it visits. The database may be running while it counts: a file or a
     * directory that is removed or cannot be read meanwhile, such as a rotated log, adds nothing and stops nothing.
     */
    static final class RegularFileBytes extends SimpleFileVisitor<Path> {
        private long total;

        long total() {
            return total;
        }

        @Override
        public FileVisitResult visitFile(final Path file, final BasicFileAttributes attributes) {
            if (attributes.isRegularFile()) total += attributes.size();
            return FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult visitFileFailed(final Path file, final IOException failure) {
            return FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult postVisitDirectory(final Path directory, final IOException failure) {
            return FileVisitResult.CONTINUE;
        }
    }

    private static String directoryName(final String name, final Request request) {
        final String identifier = request.deletion().replaceAll("[^A-Za-z0-9]", "");
        return name + "-" + TIME.format(Instant.ofEpochMilli(request.droppedAt())) + "-"
                + identifier.substring(0, Math.min(8, identifier.length()));
    }
}
