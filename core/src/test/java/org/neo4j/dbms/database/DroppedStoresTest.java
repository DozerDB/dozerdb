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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.neo4j.logging.LogAssertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.dozerdb.security.OidcSettings;
import org.dozerdb.security.SecurityEvidenceLog;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.configuration.BootloaderSettings;
import org.neo4j.configuration.Config;
import org.neo4j.configuration.GraphDatabaseInternalSettings;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.configuration.OptionalModuleSettings;
import org.neo4j.configuration.connectors.BoltConnector;
import org.neo4j.configuration.connectors.BoltConnectorInternalSettings;
import org.neo4j.configuration.ssl.SslPolicyConfig;
import org.neo4j.configuration.ssl.SslPolicyScope;
import org.neo4j.graphdb.config.Setting;
import org.neo4j.io.fs.DefaultFileSystemAbstraction;
import org.neo4j.io.layout.Neo4jLayout;
import org.neo4j.logging.AssertableLogProvider;
import org.neo4j.server.configuration.ServerSettings;

/**
 * Unit tests of {@link DroppedStores#delete} and the checks around it: it deletes a dropped database's
 * directories and refuses any name that is not one directory of the databases directory, and the system
 * database's whatever its case. Links are handled as Neo4j handles them, except where following one would reach
 * files that are not the dropped database's alone.
 */
class DroppedStoresTest {

    /** The cloud storage chunk directory, which Neo4j's cloud module declares; core reads it by name only. */
    private static final String CHUNK_PATH = "internal.dbms.cloud.storage.temp_chunk_path";

    @TempDir
    Path home;

    /** Outside the Neo4j home and every server directory: where a store directory may lead. */
    @TempDir
    Path outside;

    private final DefaultFileSystemAbstraction fileSystem = new DefaultFileSystemAbstraction();
    private Neo4jLayout layout;
    private DroppedStores droppedStores;
    /** Warnings and information are enabled, as in the security log: the default provider reports them disabled. */
    private final AssertableLogProvider logProvider = new AssertableLogProvider(false, true, true, true);

    private Path dumpsRoot;
    private Config config;

    @BeforeEach
    void setup() {
        config = OptionalModuleSettings.declaring()
                .set(GraphDatabaseSettings.neo4j_home, home)
                .set(GraphDatabaseSettings.load_csv_file_url_root, home.resolve("import"))
                // Outside the home, as in the Docker image: refused for being a server directory, not for the home.
                .set(GraphDatabaseSettings.logs_directory, outside.resolve("logs"))
                .set(GraphDatabaseSettings.plugin_dir, outside.resolve("plugins"))
                // As in the Docker image, where the home's metrics directory is a link to /metrics.
                .set(OptionalModuleSettings.metrics_directory, outside.resolve("metrics"))
                .set(
                        GraphDatabaseSettings.configuration_directory,
                        outside.resolve("etc").resolve("conf"))
                .set(GraphDatabaseSettings.seeds_path, outside.resolve("var").resolve("seeds"))
                .build();
        layout = Neo4jLayout.of(config);
        dumpsRoot = config.get(GraphDatabaseSettings.database_dumps_root_path);
        droppedStores = new DroppedStores(
                null,
                fileSystem,
                layout,
                new SecurityEvidenceLog(logProvider.getLog("security"), logProvider.getLog("diagnostics")),
                config);
    }

    @AfterEach
    void close() throws IOException {
        fileSystem.close();
    }

    @Test
    void deletesTheStoreTheTransactionLogsAndTheScriptsOfADroppedDatabase() throws IOException {
        final List<Path> directories = directoriesOf("sales");
        final Path neighbour =
                Files.createDirectories(layout.databasesDirectory().resolve("salesarchive"));

        droppedStores.delete("sales", Set.of());

        assertThat(directories).allSatisfy(directory -> assertThat(directory).doesNotExist());
        assertThat(neighbour).isDirectory();
    }

    @Test
    void refusesTheSystemDatabase() throws IOException {
        assertRefusedAndKept("system", directoriesOf("system"));
    }

    @Test
    void refusesTheSystemDatabaseWhateverTheCaseOfTheName() throws IOException {
        assertRefusedAndKept("SYSTEM", directoriesOf("system"));
    }

    @Test
    void refusesTheDatabasesDirectoryItself() throws IOException {
        final List<Path> kept = directoriesOf("sales");
        assertRefusedAndKept(".", kept);
        assertThat(layout.databasesDirectory()).isDirectory();
    }

    @Test
    void refusesTheDataDirectory() throws IOException {
        final List<Path> kept = directoriesOf("sales");
        assertRefusedAndKept("..", kept);
        assertThat(layout.databasesDirectory()).isDirectory();
    }

    @Test
    void refusesADirectoryOutsideTheDatabasesDirectory() throws IOException {
        final Path sibling = Files.createDirectories(layout.databasesDirectory().resolveSibling("outside"));
        assertRefusedAndKept("../outside", List.of(sibling));
    }

    @Test
    void refusesAnAbsolutePath() throws IOException {
        final Path elsewhere = Files.createDirectories(home.resolve("elsewhere"));
        assertRefusedAndKept(elsewhere.toString(), List.of(elsewhere));
    }

    /**
     * Neo4j's layout resolves a store directory that is a link to where it points, so a link to another
     * database's directory looks like one directory of the databases directory. It is refused, and both
     * databases' files are kept.
     */
    @Test
    void refusesAStoreDirectoryThatIsALinkToAnotherDatabasesDirectory() throws IOException {
        final List<Path> other = directoriesOf("other");
        final List<Path> sales = directoriesOf("sales");
        final Path moved = home.resolve("moved-sales");
        Files.move(sales.get(0), moved);
        link(sales.get(0), other.get(0));

        assertThatThrownBy(() -> droppedStores.delete("sales", Set.of("other")))
                .isInstanceOf(DroppedStores.LinkedDirectoryException.class);
        assertThatThrownBy(() -> droppedStores.requireOwnDirectories("sales", Optional.empty(), Set.of("other")))
                .isInstanceOf(DroppedStores.LinkedDirectoryException.class);

        assertThat(other)
                .allSatisfy(directory -> assertThat(directory.resolve("file")).hasContent("other"));
        assertThat(sales.get(0)).isSymbolicLink();
        assertThat(sales.subList(1, 3))
                .allSatisfy(directory -> assertThat(directory.resolve("file")).hasContent("sales"));
        assertThat(moved.resolve("file")).hasContent("sales");
    }

    /**
     * As in Neo4j, whose deletion does not follow links, a transaction-log or script directory that is a link is
     * removed as a link and what it points to is kept; the security log says so and names it.
     */
    @Test
    void aTransactionLogOrScriptDirectoryThatIsALinkIsRemovedAndWhatItPointsToIsKept() throws IOException {
        final List<Path> sales = directoriesOf("sales");
        final Path disk = Files.createDirectories(outside.resolve("other-disk"));
        final Path logs = disk.resolve("logs");
        final Path scripts = disk.resolve("scripts");
        Files.move(sales.get(1), logs);
        link(sales.get(1), logs);
        Files.move(sales.get(2), scripts);
        link(sales.get(2), scripts);

        assertThat(droppedStores.removeLinks("sales", Optional.empty())).isEmpty();
        droppedStores.delete("sales", Set.of());

        assertThat(sales)
                .allSatisfy(directory -> assertThat(Files.exists(directory, LinkOption.NOFOLLOW_LINKS))
                        .as(directory.toString())
                        .isFalse());
        assertThat(logs.resolve("file")).hasContent("sales");
        assertThat(scripts.resolve("file")).hasContent("sales");
        assertThat(logProvider)
                .forLevel(AssertableLogProvider.Level.WARN)
                .containsMessages(
                        "action=DROPPED_STORE_LINK resource=sales outcome=COMPLETED reason=LINK_REMOVED_TARGET_KEPT"
                                + " target=" + logs.toRealPath(),
                        "reason=LINK_REMOVED_TARGET_KEPT target=" + scripts.toRealPath());
    }

    /** A transaction-log directory that is a link to nothing is removed too. */
    @Test
    void aDanglingTransactionLogLinkIsRemoved() throws IOException {
        final List<Path> sales = directoriesOf("sales");
        Files.move(sales.get(1), home.resolve("moved-logs"));
        link(sales.get(1), home.resolve("gone"));

        droppedStores.delete("sales", Set.of());

        assertThat(Files.exists(sales.get(1), LinkOption.NOFOLLOW_LINKS)).isFalse();
        assertThat(sales.get(0)).doesNotExist();
    }

    /**
     * As in Neo4j, whose layout resolves a linked store directory to where it points, a store directory linked to
     * a directory of the database's own outside the databases directory is deleted there, and the link with it.
     * The security log names the deleted directory.
     */
    @Test
    void aStoreDirectoryLinkedToItsOwnDirectoryOutsideIsDeletedWhereItPoints() throws IOException {
        final List<Path> other = directoriesOf("other");
        final List<Path> sales = directoriesOf("sales");
        final Path target =
                Files.createDirectories(outside.resolve("other-disk")).resolve("sales-store");
        Files.move(sales.get(0), target);
        link(sales.get(0), target);
        final Path real = target.toRealPath();

        droppedStores.requireOwnDirectories("sales", Optional.empty(), Set.of("other"));
        assertThat(droppedStores.removeLinks("sales", Optional.empty())).contains(real);
        droppedStores.delete("sales", Set.of("other"));
        droppedStores.deleteLinkedStore("sales", real, Set.of("other"));

        assertThat(Files.exists(sales.get(0), LinkOption.NOFOLLOW_LINKS)).isFalse();
        assertThat(target).doesNotExist();
        assertThat(sales.get(1)).doesNotExist();
        assertThat(other)
                .allSatisfy(directory -> assertThat(directory.resolve("file")).hasContent("other"));
        assertThat(logProvider)
                .forLevel(AssertableLogProvider.Level.WARN)
                .containsMessages("action=DROPPED_STORE_LINK resource=sales outcome=COMPLETED"
                        + " reason=LINK_TARGET_DELETED target=" + real);
    }

    /**
     * A store directory linked to another database's transaction logs, into the dumps directory, or to a
     * directory that is or holds one of the server's directories is refused, and everything is kept.
     */
    @Test
    void aStoreDirectoryLinkedToFilesNotItsOwnIsRefusedAndEverythingIsKept() throws IOException {
        final List<Path> other = directoriesOf("other");
        final Path dump = Files.createDirectories(dumpsRoot.resolve("other-20261120T101500Z-3f2a9c1e"));
        Files.writeString(dump.resolve("other.dump"), "dump");
        final Path store = layout.databasesDirectory().resolve("sales");
        for (final Path target :
                List.of(other.get(1), other.get(1).getParent(), dumpsRoot, dump, layout.dataDirectory(), home)) {
            link(store, target);

            assertThatThrownBy(() -> droppedStores.delete("sales", Set.of("other")))
                    .as(target.toString())
                    .isInstanceOf(DroppedStores.LinkedDirectoryException.class);
            assertThatThrownBy(() -> droppedStores.requireOwnDirectories("sales", Optional.empty(), Set.of("other")))
                    .as(target.toString())
                    .isInstanceOf(DroppedStores.LinkedDirectoryException.class);
            assertThatThrownBy(() -> droppedStores.deleteLinkedStore("sales", target.toRealPath(), Set.of("other")))
                    .as(target.toString())
                    .isInstanceOf(DroppedStores.LinkedDirectoryException.class);

            assertThat(store).isSymbolicLink();
            Files.delete(store);
        }
        assertThat(other)
                .allSatisfy(directory -> assertThat(directory.resolve("file")).hasContent("other"));
        assertThat(dump.resolve("other.dump")).hasContent("dump");
    }

    /**
     * A store directory linked anywhere in the data directory other than to itself, or into a server directory
     * outside it (the home, logs, plugins, import, licenses and metrics directories, here logs, plugins and
     * metrics outside the home as in the Docker image), is refused whatever databases are listed, and everything
     * is kept.
     */
    @Test
    void aStoreDirectoryLinkedIntoTheDataDirectoryOrAServerDirectoryIsRefused() throws IOException {
        final List<Path> targets = List.of(
                layout.scriptRootDirectory().resolve("other"),
                layout.transactionLogsRootDirectory().resolve("unlisted"),
                layout.dataDirectory().resolve("dbms"),
                config.get(GraphDatabaseSettings.logs_directory).resolve("old"),
                config.get(GraphDatabaseSettings.plugin_dir),
                config.get(GraphDatabaseSettings.load_csv_file_url_root),
                config.get(GraphDatabaseSettings.licenses_directory),
                config.get(OptionalModuleSettings.metrics_directory).resolve("old"),
                home.resolve("elsewhere"));
        final Path store = layout.databasesDirectory().resolve("sales");
        Files.createDirectories(layout.databasesDirectory());
        for (final Path target : targets) {
            Files.createDirectories(target);
            Files.writeString(target.resolve("kept"), "kept");
            link(store, target);

            assertThatThrownBy(() -> droppedStores.requireOwnDirectories("sales", Optional.empty(), Set.of()))
                    .as(target.toString())
                    .isInstanceOf(DroppedStores.LinkedDirectoryException.class);
            assertThatThrownBy(() -> droppedStores.delete("sales", Set.of()))
                    .as(target.toString())
                    .isInstanceOf(DroppedStores.LinkedDirectoryException.class);

            assertThat(target.resolve("kept")).hasContent("kept");
            Files.delete(store);
        }
    }

    /**
     * A store directory linked to the configuration directory, configured outside the home, or to a directory in
     * it or holding it, is refused and everything is kept.
     */
    @Test
    void aStoreDirectoryLinkedIntoAnExternalConfigurationDirectoryIsRefused() throws IOException {
        assertLinkInOrAroundRefused(outside.resolve("etc").resolve("conf"));
    }

    /**
     * A store directory linked to the seeds directory, configured outside the home, or to a directory in it or
     * holding it, is refused and everything is kept.
     */
    @Test
    void aStoreDirectoryLinkedIntoAnExternalSeedsDirectoryIsRefused() throws IOException {
        assertLinkInOrAroundRefused(outside.resolve("var").resolve("seeds"));
    }

    /**
     * On a file system that ignores case, such as macOS's, a store directory whose name differs from the
     * database's only in case is the database's own, not a link.
     */
    @Test
    void aStoreDirectoryWhoseNameDiffersOnlyInCaseIsItsOwnWhereCaseIsIgnored() throws IOException {
        final Path upper = Files.createDirectories(layout.databasesDirectory().resolve("Sales"));
        Files.writeString(upper.resolve("file"), "sales");
        assumeTrue(
                Files.exists(layout.databasesDirectory().resolve("sales")),
                "the file system tells names apart by case");

        droppedStores.requireOwnDirectories("sales", Optional.empty(), Set.of());
        assertThat(droppedStores.removeLinks("sales", Optional.empty())).isEmpty();
        droppedStores.delete("sales", Set.of());

        assertThat(upper).doesNotExist();
        assertThat(logProvider).doesNotContainMessage("DROPPED_STORE_LINK");
    }

    /**
     * A database registered while its store directory was a link to another database's keeps that directory in
     * its layout, and its own drop would delete it there: refused even after the link is gone.
     */
    @Test
    void aDatabaseOpenedThroughALinkToAnotherDatabaseIsRefused() throws IOException {
        final List<Path> other = directoriesOf("other");
        directoriesOf("sales");

        assertThatThrownBy(() -> droppedStores.requireOwnDirectories(
                        "sales", Optional.of(layout.databaseLayout("other")), Set.of("other")))
                .isInstanceOf(DroppedStores.LinkedDirectoryException.class);
        assertThat(other)
                .allSatisfy(directory -> assertThat(directory.resolve("file")).hasContent("other"));
    }

    @Test
    void protectsExternallyConfiguredServerDirectoriesAndFiles() throws IOException {
        final var policy = SslPolicyConfig.forScope(SslPolicyScope.BOLT);
        final var builder = Config.newBuilder().set(GraphDatabaseSettings.neo4j_home, home);
        final List<Setting<Path>> roots = List.of(
                BootloaderSettings.lib_directory,
                BootloaderSettings.run_directory,
                BootloaderSettings.windows_tools_directory,
                GraphDatabaseInternalSettings.auth_store_directory,
                GraphDatabaseInternalSettings.scripts_dir,
                GraphDatabaseInternalSettings.composite_query_profiles_output,
                GraphDatabaseInternalSettings.spd_import_work_directory,
                policy.base_directory,
                policy.trusted_dir,
                policy.revoked_dir,
                BoltConnectorInternalSettings.protocol_capture_path,
                ServerSettings.web_dir_path);
        for (final var setting : roots) builder.set(setting, outside.resolve(setting.name()));
        final List<Setting<Path>> files = List.of(
                BootloaderSettings.pid_file,
                GraphDatabaseSettings.server_logging_config_path,
                GraphDatabaseSettings.user_logging_config_path,
                GraphDatabaseInternalSettings.system_init_file,
                policy.private_key,
                policy.public_certificate,
                new OidcSettings("corp").ca_bundle,
                BoltConnector.unix_socket_path);
        for (final var setting : files)
            builder.set(setting, outside.resolve(setting.name()).resolve("marker"));
        final Config external = builder.build();
        final List<Path> protectedPaths = DroppedStores.protectedPaths(layout, external);
        for (final var setting : roots) {
            final Path root = Files.createDirectories(external.get(setting)).toRealPath();
            assertThat(protectedPaths).as(setting.name()).contains(root);
            final Path marker = Files.writeString(root.resolve("marker"), "kept");
            assertThatThrownBy(() -> DroppedStores.requireStoreReach(layout, external, "sales", root, Set.of()))
                    .as(setting.name())
                    .isInstanceOf(DroppedStores.LinkedDirectoryException.class);
            assertThat(marker).hasContent("kept");
        }
        for (final var setting : files) {
            final Path parent =
                    Files.createDirectories(external.get(setting).getParent()).toRealPath();
            final Path file = Files.writeString(parent.resolve("marker"), "kept");
            assertThatThrownBy(() -> DroppedStores.requireStoreReach(layout, external, "sales", parent, Set.of()))
                    .as(setting.name())
                    .isInstanceOf(DroppedStores.LinkedDirectoryException.class);
            assertThat(file).hasContent("kept");
        }
        final Path privateStore =
                Files.createDirectories(outside.resolve("private-store")).toRealPath();
        DroppedStores.requireStoreReach(layout, external, "sales", privateStore, Set.of());
    }

    /**
     * A path setting the inventory does not name is protected because it is a path setting: here the cloud
     * storage chunk directory, which another module declares.
     */
    @Test
    void protectsAPathSettingThatAnotherModuleDeclares() throws IOException {
        final Path chunks = Files.createDirectories(outside.resolve("chunks")).toRealPath();
        final Config external = Config.newBuilder()
                .set(GraphDatabaseSettings.neo4j_home, home)
                .setRaw(Map.of(CHUNK_PATH, chunks.toString()))
                .build();
        assertThat(external.getDeclaredSettings()).containsKey(CHUNK_PATH);

        assertThat(DroppedStores.protectedPaths(layout, external)).contains(chunks);
        for (final Path store : List.of(chunks, chunks.getParent(), Files.createDirectory(chunks.resolve("inner")))) {
            assertThatThrownBy(() -> DroppedStores.requireStoreReach(layout, external, "sales", store, Set.of()))
                    .as(store.toString())
                    .isInstanceOf(DroppedStores.LinkedDirectoryException.class);
        }
    }

    /**
     * A path setting left at a default outside the home names a directory the server shares with other programs:
     * the chunk directory defaults to the system temporary directory. A drop never deletes that directory or one
     * that holds it, and still deletes a database's own store inside it.
     */
    @Test
    void aDefaultOutsideTheHomeIsKeptAndStoresInsideItCanStillBeDropped() throws IOException {
        final Config defaults = Config.defaults(GraphDatabaseSettings.neo4j_home, home);
        assertThat(defaults.getDeclaredSettings()).containsKey(CHUNK_PATH);
        final Path shared = ((Path) defaults.get(defaults.getDeclaredSettings().get(CHUNK_PATH))).toRealPath();
        assertThat(shared.startsWith(home.toRealPath())).isFalse();

        for (final Path store : List.of(shared, shared.getParent())) {
            assertThatThrownBy(() -> DroppedStores.requireStoreReach(layout, defaults, "sales", store, Set.of()))
                    .as(store.toString())
                    .isInstanceOf(DroppedStores.LinkedDirectoryException.class);
        }
        final Path privateStore = Files.createTempDirectory(shared, "private-store");
        try {
            DroppedStores.requireStoreReach(layout, defaults, "sales", privateStore.toRealPath(), Set.of());
        } finally {
            Files.delete(privateStore);
        }
    }

    @Test
    void checksUpdatedTlsPathsIncludingTheCertificateFileAndItsLink() throws IOException {
        final var policy = SslPolicyConfig.forScope(SslPolicyScope.HTTPS);
        final Config external = Config.newBuilder()
                .set(GraphDatabaseSettings.neo4j_home, home)
                .set(policy.enabled, false)
                .build();
        final Path source = Files.createDirectory(outside.resolve("source"));
        final Path entry = Files.createDirectory(outside.resolve("entry"));
        final Path marker = Files.writeString(source.resolve("marker"), "kept");
        final Path alias = entry.resolve("marker-link");
        link(alias, marker);
        final Path privateStore = Files.createDirectory(source.resolve("private"));

        external.setDynamicByUser(policy.public_certificate, alias, "test");
        for (final Path parent : List.of(source, entry)) {
            assertThatThrownBy(() -> DroppedStores.requireStoreReach(layout, external, "sales", parent, Set.of()))
                    .isInstanceOf(DroppedStores.LinkedDirectoryException.class);
        }
        DroppedStores.requireStoreReach(layout, external, "sales", privateStore, Set.of());
        assertThat(marker).hasContent("kept");
    }

    @Test
    void checksACapturedStorePathAsWellAsItsCurrentTarget() throws IOException {
        final Path privateStore = Files.createDirectory(outside.resolve("private"));
        final Path captured = Files.createDirectories(config.get(GraphDatabaseSettings.logs_directory))
                .resolve("captured");
        link(captured, privateStore);

        assertThatThrownBy(() -> DroppedStores.requireStoreReach(layout, config, "sales", captured, Set.of()))
                .isInstanceOf(DroppedStores.LinkedDirectoryException.class);
        DroppedStores.requireStoreReach(layout, config, "sales", privateStore, Set.of());
    }

    @Test
    void keepsTheDirectoryEntryThatAConfiguredServerPathDependsOn() throws IOException {
        final Path entries = Files.createDirectory(outside.resolve("entries"));
        final Path base = Files.createDirectory(outside.resolve("base"));
        final Path entry = entries.resolve("current");
        link(entry, base);
        final Config external = Config.newBuilder()
                .set(GraphDatabaseSettings.neo4j_home, home)
                .set(BootloaderSettings.lib_directory, entry.resolve("lib"))
                .build();
        assertThatThrownBy(() -> DroppedStores.requireStoreReach(layout, external, "sales", entries, Set.of()))
                .isInstanceOf(DroppedStores.LinkedDirectoryException.class);
        final Path privateStore = Files.createDirectory(base.resolve("private"));
        DroppedStores.requireStoreReach(layout, external, "sales", privateStore, Set.of());
    }

    private void assertLinkInOrAroundRefused(final Path directory) throws IOException {
        final Path kept = Files.createDirectories(directory.resolve("inner")).resolve("kept");
        Files.writeString(kept, "kept");
        final Path store = layout.databasesDirectory().resolve("sales");
        Files.createDirectories(layout.databasesDirectory());
        for (final Path target : List.of(directory, directory.resolve("inner"), directory.getParent())) {
            link(store, target);
            final Path real = target.toRealPath();

            assertThatThrownBy(() -> droppedStores.requireOwnDirectories("sales", Optional.empty(), Set.of()))
                    .as(target.toString())
                    .isInstanceOf(DroppedStores.LinkedDirectoryException.class);
            assertThatThrownBy(() -> droppedStores.delete("sales", Set.of()))
                    .as(target.toString())
                    .isInstanceOf(DroppedStores.LinkedDirectoryException.class);
            assertThatThrownBy(() -> droppedStores.deleteLinkedStore("sales", real, Set.of()))
                    .as(target.toString())
                    .isInstanceOf(DroppedStores.LinkedDirectoryException.class);

            assertThat(store).isSymbolicLink();
            assertThat(kept).hasContent("kept");
            Files.delete(store);
        }
    }

    private static void link(final Path link, final Path target) throws IOException {
        try {
            Files.createSymbolicLink(link, target);
        } catch (UnsupportedOperationException | IOException noLinks) {
            assumeTrue(false, "symbolic links cannot be made here");
        }
    }

    private void assertRefusedAndKept(final String name, final List<Path> kept) {
        assertThatThrownBy(() -> droppedStores.delete(name, Set.of())).isInstanceOf(IOException.class);
        assertThat(kept).allSatisfy(directory -> assertThat(directory).isDirectory());
    }

    /** Creates, with a file in each, the store, transaction-log and script directories of the name. */
    private List<Path> directoriesOf(final String name) throws IOException {
        final var databaseLayout = layout.databaseLayout(name);
        final List<Path> directories = List.of(
                databaseLayout.databaseDirectory(),
                databaseLayout.getTransactionLogsDirectory(),
                databaseLayout.getScriptDirectory());
        for (final Path directory : directories) {
            Files.createDirectories(directory);
            Files.writeString(directory.resolve("file"), name);
        }
        return directories;
    }
}
