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

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import inet.ipaddr.IPAddressString;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.neo4j.configuration.Config;
import org.neo4j.configuration.DozerDbSettings;
import org.neo4j.configuration.GraphDatabaseInternalSettings;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.configuration.connectors.BoltConnector;
import org.neo4j.configuration.ssl.SslPolicyConfig;
import org.neo4j.configuration.ssl.SslPolicyScope;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.exceptions.Neo4jException;
import org.neo4j.exceptions.LoadExternalResourceException;
import org.neo4j.graphdb.security.URLAccessChecker;
import org.neo4j.harness.DozerDbBuilders;
import org.neo4j.harness.Neo4j;
import org.neo4j.harness.Neo4jBuilder;
import org.neo4j.internal.kernel.api.security.CommunitySecurityLog;
import org.neo4j.internal.kernel.api.security.SecurityAuthorizationHandler;
import org.neo4j.internal.kernel.api.security.SecurityContext;
import org.neo4j.kernel.impl.security.WebURLAccessRule;
import org.neo4j.procedure.Context;
import org.neo4j.procedure.Mode;
import org.neo4j.procedure.Name;
import org.neo4j.procedure.Procedure;

/**
 * The hardened profile's outbound, socket, import and password-reset limits, each beside the unchanged default: one
 * server in the hardened profile (Bolt over TLS) and one with Neo4j's defaults, both used through the driver.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HardenedLimitsIntegrationTest {
    private static final String ADMIN_PASSWORD = "admin-password-123";
    /** A password in Neo4j's stored form: version, hash and salt. No test logs in with it. */
    private static final String ENCRYPTED_PASSWORD = "1," + "ab".repeat(32) + "," + "cd".repeat(32);

    private static final String BLOCKED = "is blocked via the configuration property internal.dbms.cypher_ip_blocklist";

    private Path directory;
    private Path outside;
    private HttpServer web;
    private int webPort;
    private final AtomicInteger webRequests = new AtomicInteger();
    private Neo4j hardened;
    private Neo4j standard;
    private Driver hardenedAdmin;
    private Driver standardAdmin;

    public static final class Checked {
        public String url;

        public Checked(String url) {
            this.url = url;
        }
    }

    /** What a plugin such as APOC does before it fetches: it asks the procedure URL checker. */
    public static final class Probe {
        @Context
        public URLAccessChecker urls;

        @Procedure(name = "probe.checkUrl", mode = Mode.READ)
        public Stream<Checked> checkUrl(@Name("url") String url) throws Exception {
            return Stream.of(new Checked(urls.checkURL(URI.create(url).toURL()).toString()));
        }
    }

    @BeforeAll
    void start(@TempDir Path directory) throws Exception {
        this.directory = directory;
        outside = Files.writeString(directory.resolve("outside.csv"), "outside-marker\n");
        Files.createDirectories(directory.resolve("outside-directory"));
        Files.writeString(directory.resolve("outside-directory/inner.csv"), "outside-marker\n");
        web = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        webPort = web.getAddress().getPort();
        web.createContext("/", exchange -> {
            webRequests.incrementAndGet();
            String location =
                    switch (exchange.getRequestURI().getPath()) {
                        case "/hop" -> "/data.csv";
                        case "/escape" -> "http://[::1]:" + webPort + "/data.csv";
                        default -> null;
                    };
            if (location != null) {
                exchange.getResponseHeaders().add("Location", location);
                exchange.sendResponseHeaders(302, -1);
            } else {
                byte[] body = "a\nb\n".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        web.start();
        securityLog = SecurityLogFile.in(directory.resolve("hardened-logs"));
        hardened = hardened("hardened")
                .withConfig(GraphDatabaseSettings.server_logging_config_path, securityLog.configuration())
                .withProcedure(Probe.class)
                .build();
        hardenedAdmin = administrator(hardened, true);
        standard = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(GraphDatabaseSettings.load_csv_file_url_root, imports("standard"))
                .withProcedure(Probe.class)
                .build();
        standardAdmin = administrator(standard, false);
    }

    @AfterAll
    void stop() {
        for (AutoCloseable resource : new AutoCloseable[] {hardenedAdmin, standardAdmin, hardened, standard}) {
            try {
                if (resource != null) {
                    resource.close();
                }
            } catch (Exception ignored) {
                // The remaining resources are still closed.
            }
        }
        web.stop(0);
    }

    // Outbound addresses

    /** The server's security log; refused imports are written there. */
    private SecurityLogFile securityLog;

    /** How the hardened servers of this class resolve a host name for the address check; a test replaces it. */
    private volatile HardenedImports.Resolver resolver = InetAddress::getAllByName;

    @Test
    void theHardenedProfileRefusesAWebImportFromAPrivateAddress() throws Exception {
        int before = webRequests.get();
        var failure = assertThrows(
                Neo4jException.class,
                () -> rows(
                        hardenedAdmin, "LOAD CSV FROM 'http://127.0.0.1:" + webPort + "/data.csv' AS row RETURN row"));
        assertTrue(failure.getMessage().contains(BLOCKED), failure.getMessage());
        assertEquals(before, webRequests.get(), "the refused import still reached the private address");
        // The refusal is in the security log with the user, and without the address the client asked for.
        String line = securityLog.await("action=AUTHORIZATION_DENIED", "reason=HARDENED_IMPORT");
        assertTrue(line.contains("[neo4j:neo4j]"), line);
        // A denial's level, so a security logger at WARN or ERROR still gets it.
        assertTrue(line.startsWith("ERROR "), line);
        assertFalse(line.contains("127.0.0.1:" + webPort + "/data.csv"), line);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(
            strings = {
                "http://127.0.0.1/x",
                "https://127.8.9.10/x",
                "http://0.0.0.0/x",
                "http://10.1.2.3/x",
                "http://100.64.0.1/x",
                "http://169.254.169.254/latest/meta-data/",
                "https://172.16.0.1/x",
                "http://172.31.255.255/x",
                "ftp://192.168.1.1/x",
                "http://[::1]/x",
                "http://[::ffff:127.0.0.1]/x",
                "http://[fe80::1]/x",
                "https://[fd00::1]/x",
                "http://[64:ff9b::a00:1]/x",
                "http://[64:ff9b:1::a00:1]/x",
                "http://192.0.0.170/x",
                "http://198.18.0.1/x",
                "https://[fec0::1]/x"
            })
    void theHardenedProfileRefusesPrivateAddressesToTheProcedureUrlChecker(String url) {
        var failure = assertThrows(
                Neo4jException.class,
                () -> rows(hardenedAdmin, "CALL probe.checkUrl('" + url + "') YIELD url RETURN url"));
        assertTrue(failure.getMessage().contains(BLOCKED), failure.getMessage());
        // Neo4j's default has no blocklist: the checker hands the address back.
        assertEquals(
                1,
                rows(standardAdmin, "CALL probe.checkUrl('" + url + "') YIELD url RETURN url")
                        .size());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(
            strings = {
                "http://93.184.216.34/x",
                "https://93.184.216.34/x",
                "http://172.32.0.1/x",
                "http://[2001:db8::1]/x"
            })
    void theHardenedProfileLeavesPublicAddressesToTheProcedureUrlChecker(String url) {
        assertEquals(
                1,
                rows(hardenedAdmin, "CALL probe.checkUrl('" + url + "') YIELD url RETURN url")
                        .size());
    }

    @Test
    void anExplicitBlocklistReplacesTheHardenedDefaultAndIsCheckedOnEveryRedirect() throws Exception {
        try (var server = hardened("explicit")
                        .withConfig(
                                GraphDatabaseInternalSettings.cypher_ip_blocklist,
                                List.of(new IPAddressString("::1/128")))
                        .build();
                var admin = administrator(server, true)) {
            // The operator's list does not name 127.0.0.1, so the import follows the redirect and reads the rows.
            assertEquals(
                    List.of("a", "b"),
                    rows(admin, "LOAD CSV FROM 'http://127.0.0.1:" + webPort + "/hop' AS row RETURN row[0]"));
            int before = webRequests.get();
            var failure = assertThrows(
                    Neo4jException.class,
                    () -> rows(admin, "LOAD CSV FROM 'http://127.0.0.1:" + webPort + "/escape' AS row RETURN row"));
            assertTrue(failure.getMessage().contains(BLOCKED), failure.getMessage());
            assertEquals(before + 1, webRequests.get(), "only the redirecting hop may be requested");
        }
    }

    @Test
    void theDefaultProfileStillImportsFromAPrivateAddress() {
        assertEquals(
                List.of("a", "b"),
                rows(standardAdmin, "LOAD CSV FROM 'http://127.0.0.1:" + webPort + "/hop' AS row RETURN row[0]"));
    }

    @Test
    void theHardenedProfileWarnsWhenAnExplicitBlocklistLeavesThisHostOrLinkLocalOpen() throws Exception {
        var logs = debugLog("narrow-logs");
        try (var server = offline(hardened("narrow"))
                .withConfig(
                        GraphDatabaseInternalSettings.cypher_ip_blocklist,
                        List.of(
                                new IPAddressString("127.0.0.0/8"),
                                new IPAddressString("::1/128"),
                                new IPAddressString("10.0.0.0/8")))
                .withConfig(GraphDatabaseSettings.server_logging_config_path, logs.resolve("logs.xml"))
                .build()) {}
        var log = Files.readString(logs.resolve("debug.log"));
        assertTrue(
                log.contains("WARN  internal.dbms.cypher_ip_blocklist is set explicitly and does not block"
                        + " 0.0.0.0/8, ::/128, 169.254.0.0/16, fe80::/10"),
                log);
    }

    @Test
    void theHardenedProfileDoesNotWarnWhenAnExplicitBlocklistCoversThisHostAndLinkLocal() throws Exception {
        var logs = debugLog("covering-logs");
        try (var server = offline(hardened("covering"))
                .withConfig(
                        GraphDatabaseInternalSettings.cypher_ip_blocklist,
                        List.of(
                                new IPAddressString("0.0.0.0/8"),
                                new IPAddressString("::/128"),
                                new IPAddressString("127.0.0.0/8"),
                                new IPAddressString("::1/128"),
                                new IPAddressString("169.254.0.0/16"),
                                new IPAddressString("fe80::/10")))
                .withConfig(GraphDatabaseSettings.server_logging_config_path, logs.resolve("logs.xml"))
                .build()) {}
        var log = Files.readString(logs.resolve("debug.log"));
        assertTrue(log.contains("dbms.security.hardened"), "the debug log was not written: " + log);
        assertFalse(log.contains("internal.dbms.cypher_ip_blocklist is set explicitly"), log);
    }

    /** Connect and read timeouts are on the connection before it is made, also after a redirect. */
    @Test
    void theHardenedProfileSetsTheImportTimeoutsBeforeConnecting() throws Exception {
        var config = Config.newBuilder()
                .set(GraphDatabaseInternalSettings.cypher_ip_blocklist, List.of(new IPAddressString("::1/128")))
                .build();
        var rule = new HardenedImports.CheckedWeb(config);
        for (var path : List.of("/data.csv", "/hop")) {
            var connection = rule.validate(
                    URI.create("http://127.0.0.1:" + webPort + path).toURL(),
                    new SecurityAuthorizationHandler(CommunitySecurityLog.NULL_LOG),
                    SecurityContext.AUTH_DISABLED);
            assertEquals(WebURLAccessRule.CONNECTION_TIMEOUT, connection.getConnectTimeout(), path);
            assertEquals(WebURLAccessRule.READ_TIMOUT, connection.getReadTimeout(), path);
        }
    }

    /**
     * DNS rebinding: the name passes the check with a public address and resolves to a private one when the
     * connection is made. The https connection must be refused before it reaches the private address.
     */
    @Test
    void anHttpsImportNeverConnectsToABlockedAddressTheNameResolvesToLater() throws Exception {
        var accepted = new AtomicInteger();
        try (var listener = new ServerSocket(0)) {
            var acceptor = new Thread(() -> {
                while (true) {
                    try (var connection = listener.accept()) {
                        accepted.incrementAndGet();
                    } catch (IOException closed) {
                        return;
                    }
                }
            });
            acceptor.setDaemon(true);
            acceptor.start();
            var config = Config.newBuilder()
                    .set(GraphDatabaseInternalSettings.cypher_ip_blocklist, HardenedImports.PRIVATE_RANGES)
                    .build();
            var publicAddress = new InetAddress[] {InetAddress.getByName("93.184.216.34")};
            var rule = new HardenedImports.CheckedWeb(config, host -> publicAddress);
            var url = URI.create("https://localhost:" + listener.getLocalPort() + "/data.csv")
                    .toURL();
            assertThatThrownBy(() -> rule.getReader(
                            url,
                            new SecurityAuthorizationHandler(CommunitySecurityLog.NULL_LOG),
                            SecurityContext.AUTH_DISABLED))
                    .hasStackTraceContaining(BLOCKED);
            assertEquals(0, accepted.get(), "the https import connected to the blocked address");
        }
    }

    /**
     * The same rebinding against a running server, through the driver: the address check that refuses when the
     * socket connects knows nothing of the user, so the refusal is written for the user whose URL was checked.
     * It is in the security log once, without the URL.
     */
    @Test
    void anHttpsImportRefusedWhenItsSocketConnectsIsInTheSecurityLogOnce() throws Exception {
        var accepted = new AtomicInteger();
        var asked = new AtomicInteger();
        try (var listener = new ServerSocket(0)) {
            var acceptor = new Thread(() -> {
                while (true) {
                    try (var connection = listener.accept()) {
                        accepted.incrementAndGet();
                    } catch (IOException closed) {
                        return;
                    }
                }
            });
            acceptor.setDaemon(true);
            acceptor.start();
            var publicAddress = new InetAddress[] {InetAddress.getByName("93.184.216.34")};
            int before = securityLog
                    .matching("action=AUTHORIZATION_DENIED", "reason=HARDENED_IMPORT")
                    .size();
            String address = "localhost:" + listener.getLocalPort();
            resolver = host -> {
                asked.incrementAndGet();
                return publicAddress;
            };
            try {
                var failure = assertThrows(
                        Neo4jException.class,
                        () -> rows(
                                hardenedAdmin,
                                "LOAD CSV FROM 'https://importer:url-canary@" + address
                                        + "/data.csv?token=query-canary' AS row RETURN row"));
                // The client is told that the load failed; the address that was refused is the server's finding.
                assertTrue(failure.getMessage().contains("Couldn't load the external resource"), failure.getMessage());
            } finally {
                resolver = InetAddress::getAllByName;
            }
            assertTrue(asked.get() > 0, "the check did not use the name's public address");
            assertEquals(0, accepted.get(), "the https import connected to the blocked address");
            // Denials and logins are written in order: once this later login is there, so is every line of the import.
            try (var stranger = driver(hardened, true, "after-connect-refusal", "wrong-password-000")) {
                assertThrows(Neo4jException.class, stranger::verifyConnectivity);
            }
            securityLog.await("action=AUTHENTICATION_FAILURE", "attemptedUser=after-connect-refusal");
            var lines = securityLog.matching("action=AUTHORIZATION_DENIED", "reason=HARDENED_IMPORT");
            assertEquals(before + 1, lines.size(), securityLog.text());
            String line = lines.get(lines.size() - 1);
            assertTrue(line.contains("[neo4j:neo4j]"), line);
            assertTrue(line.startsWith("ERROR "), line);
            String text = securityLog.text();
            assertFalse(text.contains("url-canary") || text.contains("query-canary") || text.contains(address), text);
        }
    }

    // Unix socket authentication

    /**
     * Neo4j 5.26 has no setting for an authentication-free Unix socket: the socket has one internal switch, which the
     * profile refuses, and it authenticates whenever it is on. The name later Neo4j versions use is not a setting
     * here, so a configuration that carries it is refused by Neo4j's strict validation in either profile. This is a
     * tripwire on upstream behaviour, not a test of DozerDB code: if a later 5.26 patch declares the setting, it
     * fails and the later line's refusal and warning must be brought here.
     */
    @ParameterizedTest(name = "hardened={0}")
    @ValueSource(booleans = {true, false})
    void aConfigurationThatAsksForAnAuthenticationFreeSocketIsRefusedAsAnUnknownSetting(boolean profile) {
        assertThatThrownBy(() -> Config.newBuilder()
                        .set(GraphDatabaseSettings.strict_config_validation, true)
                        .set(DozerDbSettings.security_hardened, profile)
                        .setRaw(Map.of("server.bolt.unix_socket_auth", "false"))
                        .build())
                .hasMessageContaining(
                        "Unrecognized setting. No declared setting with name: server.bolt.unix_socket_auth");
    }

    // File imports

    @Test
    void theHardenedProfileConfinesFileImportsByRealPathAtReadTime() throws Exception {
        var imports = imports("hardened");
        // Created while the server runs: a link to a file, a link to a directory and a link that stays inside.
        Files.createSymbolicLink(imports.resolve("escape.csv"), outside);
        Files.createSymbolicLink(imports.resolve("escape-directory"), directory.resolve("outside-directory"));
        Files.createSymbolicLink(imports.resolve("inside.csv"), imports.resolve("rows.csv"));
        for (var url : List.of("file:///escape.csv", "file:///escape-directory/inner.csv")) {
            var failure = assertThrows(
                    Neo4jException.class,
                    () -> rows(hardenedAdmin, "LOAD CSV FROM '" + url + "' AS row RETURN row[0]"),
                    url);
            assertTrue(failure.getMessage().contains("outside the import directory"), failure.getMessage());
            assertFalse(failure.getMessage().contains("outside-marker"), failure.getMessage());
        }
        assertEquals(List.of("1", "2"), rows(hardenedAdmin, "LOAD CSV FROM 'file:///rows.csv' AS row RETURN row[0]"));
        assertEquals(List.of("1", "2"), rows(hardenedAdmin, "LOAD CSV FROM 'file:///inside.csv' AS row RETURN row[0]"));
    }

    @Test
    void theHardenedProfileRefusesAnImportDirectoryThatBecameALinkAfterStartup() throws Exception {
        var builder = hardened("late");
        var imports = imports("late");
        Files.delete(imports.resolve("rows.csv"));
        Files.delete(imports);
        try (var server = builder.build();
                var admin = administrator(server, true)) {
            // Missing at startup, then created as a link to a directory the startup check never saw.
            Files.createSymbolicLink(imports, directory.resolve("outside-directory"));
            var failure = assertThrows(
                    Neo4jException.class, () -> rows(admin, "LOAD CSV FROM 'file:///inner.csv' AS row RETURN row[0]"));
            assertTrue(failure.getMessage().contains("no longer the directory it was"), failure.getMessage());
            // Created as a directory in the place it was configured, it is served.
            Files.delete(imports);
            Files.createDirectories(imports);
            Files.writeString(imports.resolve("rows.csv"), "1\n2\n");
            assertEquals(List.of("1", "2"), rows(admin, "LOAD CSV FROM 'file:///rows.csv' AS row RETURN row[0]"));
        }
    }

    @Test
    void theHardenedProfileReportsAMissingFileWithNeo4jsError() {
        String statement = "LOAD CSV FROM 'file:///missing.csv' AS row RETURN row";
        var hardenedFailure = assertThrows(Neo4jException.class, () -> rows(hardenedAdmin, statement));
        var standardFailure = assertThrows(Neo4jException.class, () -> rows(standardAdmin, statement));
        assertEquals(standardFailure.code(), hardenedFailure.code());
        assertEquals(standardFailure.getMessage(), hardenedFailure.getMessage());
    }

    /** A missing file is refused when it is checked, so the reader never opens a name that was not resolved. */
    @Test
    void theHardenedProfileRefusesAMissingFileBeforeTheReaderOpensIt() throws Exception {
        var config = Config.newBuilder()
                .set(GraphDatabaseSettings.load_csv_file_url_root, imports("missing"))
                .build();
        var rule = new HardenedImports.ConfinedFiles(config);
        assertThatThrownBy(() -> rule.validate(
                        URI.create("file:///missing.csv"),
                        new SecurityAuthorizationHandler(CommunitySecurityLog.NULL_LOG),
                        SecurityContext.AUTH_DISABLED))
                .isInstanceOf(LoadExternalResourceException.class)
                .hasMessage("Couldn't load the external resource at: file:///missing.csv");
    }

    @Test
    void theDefaultProfileStillFollowsALinkInsideTheImportDirectory() throws Exception {
        Files.createSymbolicLink(imports("standard").resolve("escape.csv"), outside);
        assertEquals(
                List.of("outside-marker"),
                rows(standardAdmin, "LOAD CSV FROM 'file:///escape.csv' AS row RETURN row[0]"));
    }

    // Password reset

    @Test
    void theHardenedProfileRequiresAChangeAfterAnAdministratorSetsAnotherUsersPassword() {
        run(hardenedAdmin, "CREATE USER reset SET PASSWORD 'first-password-1' CHANGE NOT REQUIRED");
        assertFalse(changeRequired(hardenedAdmin, "reset"));
        run(hardenedAdmin, "ALTER USER reset SET PASSWORD 'second-password-2'");
        assertTrue(changeRequired(hardenedAdmin, "reset"), "the reset password can be kept");
        try (var user = driver(hardened, true, "reset", "second-password-2")) {
            var failure = assertThrows(Neo4jException.class, () -> rows(user, "RETURN 1"));
            assertEquals("Neo.ClientError.Security.CredentialsExpired", failure.code());
        }
        // A parameterised name and password take the same path.
        run(hardenedAdmin, "ALTER USER reset SET PASSWORD CHANGE NOT REQUIRED");
        try (var system = hardenedAdmin.session(SessionConfig.forDatabase("system"))) {
            system.run(
                            "ALTER USER $name SET PASSWORD $password",
                            Map.of("name", "reset", "password", "third-password-3"))
                    .consume();
        }
        assertTrue(changeRequired(hardenedAdmin, "reset"));
        // SET AUTH 'native' sets the same native password.
        run(hardenedAdmin, "ALTER USER reset SET PASSWORD CHANGE NOT REQUIRED");
        run(hardenedAdmin, "ALTER USER reset SET AUTH 'native' {SET PASSWORD 'auth-password-5'}");
        assertTrue(changeRequired(hardenedAdmin, "reset"));
        // So does a password given as its stored hash.
        run(hardenedAdmin, "ALTER USER reset SET PASSWORD CHANGE NOT REQUIRED");
        run(hardenedAdmin, "ALTER USER reset SET ENCRYPTED PASSWORD '" + ENCRYPTED_PASSWORD + "'");
        assertTrue(changeRequired(hardenedAdmin, "reset"));
        // An explicit clause is obeyed.
        run(hardenedAdmin, "ALTER USER reset SET PASSWORD 'fourth-password-4' CHANGE NOT REQUIRED");
        assertFalse(changeRequired(hardenedAdmin, "reset"));
        // A change that sets no password leaves the flag alone.
        run(hardenedAdmin, "ALTER USER reset SET STATUS ACTIVE");
        assertFalse(changeRequired(hardenedAdmin, "reset"));
        // An administrator's own password is not another user's.
        run(hardenedAdmin, "CREATE USER second SET PASSWORD 'second-admin-1' CHANGE NOT REQUIRED");
        run(hardenedAdmin, "GRANT ROLE admin TO second");
        try (var second = driver(hardened, true, "second", "second-admin-1")) {
            run(second, "ALTER USER second SET PASSWORD 'second-admin-2'");
        }
        assertFalse(changeRequired(hardenedAdmin, "second"));
    }

    @Test
    void theDefaultProfileKeepsTheStoredFlagWhenAnAdministratorSetsAPassword() {
        run(standardAdmin, "CREATE USER reset SET PASSWORD 'first-password-1' CHANGE NOT REQUIRED");
        run(standardAdmin, "ALTER USER reset SET PASSWORD 'second-password-2'");
        assertFalse(changeRequired(standardAdmin, "reset"));
        run(standardAdmin, "ALTER USER reset SET PASSWORD CHANGE REQUIRED");
        run(standardAdmin, "ALTER USER reset SET PASSWORD 'third-password-3'");
        assertTrue(changeRequired(standardAdmin, "reset"));
    }

    // Fixtures

    /** A directory whose {@code logs.xml} sends the server's log, level and message only, to its {@code debug.log}. */
    private Path debugLog(String name) throws IOException {
        var logs = Files.createDirectories(directory.resolve(name));
        Files.writeString(
                logs.resolve("logs.xml"),
                """
            <Configuration status="ERROR"><Appenders>
              <File name="Debug" fileName="%s"><PatternLayout pattern="%%-5p %%m%%n"/></File>
            </Appenders><Loggers><Root level="INFO"><AppenderRef ref="Debug"/></Root></Loggers></Configuration>
            """
                        .formatted(logs.resolve("debug.log")));
        return logs;
    }

    private Path imports(String name) throws IOException {
        var imports = directory.resolve(name).resolve("import");
        if (!Files.exists(imports)) {
            Files.createDirectories(imports);
            Files.writeString(imports.resolve("rows.csv"), "1\n2\n");
        }
        return imports;
    }

    /**
     * A server in the hardened profile whose only client connector is Bolt with required TLS, on the certificate the
     * harness creates.
     */
    private Neo4jBuilder hardened(String name) throws IOException {
        var bolt = SslPolicyConfig.forScope(SslPolicyScope.BOLT);
        var https = SslPolicyConfig.forScope(SslPolicyScope.HTTPS);
        HardenedImports.Resolver names = host -> resolver.addresses(host);
        return new org.neo4j.harness.internal.DozerDbInProcessNeo4jBuilder() {
            @Override
            protected org.neo4j.dbms.api.DatabaseManagementService createNeo(
                    Config config, org.neo4j.graphdb.facade.ExternalDependencies dependencies) {
                var extra = dependencies.dependencies() == null
                        ? new org.neo4j.collection.Dependencies()
                        : new org.neo4j.collection.Dependencies(dependencies.dependencies());
                extra.satisfyDependency(names);
                return super.createNeo(
                        config,
                        org.neo4j.graphdb.facade.GraphDatabaseDependencies.newDependencies(dependencies)
                                .dependencies(extra));
            }
        }.withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(DozerDbSettings.security_hardened, true)
                .withConfig(GraphDatabaseSettings.routing_enabled, false)
                .withConfig(BoltConnector.enabled, true)
                .withConfig(BoltConnector.encryption_level, BoltConnector.EncryptionLevel.REQUIRED)
                .withConfig(bolt.trust_expired, false)
                .withConfig(https.trust_expired, false)
                // Neo4j 5.26 leaves hostname verification off unless set; the profile requires it.
                .withConfig(bolt.verify_hostname, true)
                .withConfig(https.verify_hostname, true)
                .withConfig(GraphDatabaseSettings.load_csv_file_url_root, imports(name));
    }

    /** The same profile with every client connector off, for a start that must be refused. */
    private static Neo4jBuilder offline(Neo4jBuilder builder) {
        return builder.withConfig(BoltConnector.enabled, false);
    }

    private static Driver driver(Neo4j server, boolean tls, String user, String password) {
        var address = server.boltURI().toString();
        return GraphDatabase.driver(
                tls ? address.replaceFirst("^bolt:", "bolt+ssc:") : address, AuthTokens.basic(user, password));
    }

    private static Driver administrator(Neo4j server, boolean tls) {
        try (var bootstrap = driver(server, tls, "neo4j", "neo4j");
                var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
            system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO $password", Map.of("password", ADMIN_PASSWORD))
                    .consume();
        }
        return driver(server, tls, "neo4j", ADMIN_PASSWORD);
    }

    private static List<Object> rows(Driver driver, String statement) {
        try (var session = driver.session(SessionConfig.forDatabase("neo4j"))) {
            return session.run(statement).list(row -> row.get(0).asObject());
        }
    }

    private static void run(Driver driver, String statement) {
        try (var session = driver.session(SessionConfig.forDatabase("system"))) {
            session.run(statement).consume();
        }
    }

    private static boolean changeRequired(Driver driver, String user) {
        try (var session = driver.session(SessionConfig.forDatabase("system"))) {
            return session.run(
                            "SHOW USERS YIELD user, passwordChangeRequired WHERE user = $user"
                                    + " RETURN passwordChangeRequired",
                            Map.of("user", user))
                    .single()
                    .get(0)
                    .asBoolean();
        }
    }
}
