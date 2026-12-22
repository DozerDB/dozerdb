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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.dozerdb.test.WaitLimit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.configuration.connectors.HttpsConnector;
import org.neo4j.configuration.ssl.SslPolicyConfig;
import org.neo4j.configuration.ssl.SslPolicyScope;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Session;
import org.neo4j.driver.SessionConfig;
import org.neo4j.harness.DozerDbBuilders;
import org.neo4j.harness.Neo4j;

/**
 * A credential that differs from an accepted one only in letter case is another credential, on a connection that
 * already carried the accepted one as much as on a new connection. Every request here is written to a raw HTTP/1.1
 * connection (plain and TLS), so the test decides which requests share a connection; one more case reuses an HTTP/2
 * connection through the JDK client.
 */
class HttpCredentialCaseIntegrationTest {

    private static final String PASSWORD = "case-canary-Password-123";
    private static final String STATEMENT = "SHOW CURRENT USER YIELD user RETURN user";

    @TempDir
    static Path home;

    private static OidcAdmissionIntegrationTest.Provider provider;
    private static Neo4j server;
    private static SSLContext trust;
    private static SecurityLogFile log;

    @BeforeAll
    static void start() throws Exception {
        provider = new OidcAdmissionIntegrationTest.Provider(Files.createDirectories(home.resolve("provider")));
        log = SecurityLogFile.in(home.resolve("logs"));
        server = OidcAdmissionIntegrationTest.oidc(DozerDbBuilders.newInProcessBuilder(), provider)
                .withConfig(new OidcSettings("fixture").group_to_role_mapping, "/db-service=reader")
                .withConfig(new OidcSettings("fixture").jwks_uri, provider.issuer() + "/jwks")
                // The harness then writes a self-signed certificate and turns the HTTPS policy on.
                .withConfig(HttpsConnector.enabled, true)
                // The refusals below are deliberate; the login rate limit must not answer in their place.
                .withConfig(GraphDatabaseSettings.auth_max_failed_attempts, 0)
                .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                .build();
        trust = trustOf(server);
        try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
            system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO '" + PASSWORD + "'")
                    .consume();
        }
    }

    @AfterAll
    static void stop() {
        if (server != null) server.close();
        if (provider != null) provider.close();
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({"HTTP,BEARER", "HTTP,BASIC", "HTTPS,BEARER", "HTTPS,BASIC"})
    void aCaseVariantIsRefusedOnTheConnectionThatAcceptedTheCredential(Transport transport, Scheme scheme)
            throws Exception {
        String accepted = scheme.credential();
        for (String variant : caseVariants(accepted)) {
            try (var connection = new Connection(transport)) {
                connection.expectAccepted(accepted, scheme.user);
                connection.expectRefused(variant);
                connection.expectAccepted(accepted, scheme.user);
                connection.expectRefused(variant);
            }
        }
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({"HTTP,BEARER", "HTTP,BASIC", "HTTPS,BEARER", "HTTPS,BASIC"})
    void theCredentialIsAcceptedOnTheConnectionThatRefusedItsCaseVariant(Transport transport, Scheme scheme)
            throws Exception {
        String accepted = scheme.credential();
        for (String variant : caseVariants(accepted)) {
            try (var connection = new Connection(transport)) {
                connection.expectRefused(variant);
                connection.expectAccepted(accepted, scheme.user);
                connection.expectRefused(variant);
            }
        }
    }

    /** Each request on a connection of its own: nothing kept from an earlier request can answer for it. */
    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({"HTTP,BEARER", "HTTP,BASIC", "HTTPS,BEARER", "HTTPS,BASIC"})
    void aCaseVariantIsRefusedOnAConnectionOfItsOwn(Transport transport, Scheme scheme) throws Exception {
        String accepted = scheme.credential();
        for (String variant : caseVariants(accepted)) {
            try (var connection = new Connection(transport)) {
                connection.expectRefused(variant);
            }
            try (var connection = new Connection(transport)) {
                connection.expectAccepted(accepted, scheme.user);
            }
        }
    }

    /** Only the credential is compared exactly: the scheme word may be written in any case, as HTTP allows. */
    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({"HTTP,BEARER", "HTTP,BASIC", "HTTPS,BEARER", "HTTPS,BASIC"})
    void theSchemeWordMayBeWrittenInAnyCase(Transport transport, Scheme scheme) throws Exception {
        String accepted = scheme.credential();
        int space = accepted.indexOf(' ');
        try (var connection = new Connection(transport)) {
            connection.expectAccepted(accepted, scheme.user);
            String word = accepted.substring(0, space);
            connection.expectAccepted(word.toLowerCase(Locale.ROOT) + accepted.substring(space), scheme.user);
            connection.expectAccepted(word.toUpperCase(Locale.ROOT) + accepted.substring(space), scheme.user);
        }
    }

    /**
     * HTTP/2 carries header fields in another encoding; the same sequence on one HTTP/2 connection.
     *
     * <p>A request with a case variant ends with its header block and has no body. The server refuses a credential on
     * the header block alone, and it follows a refusal that is complete before the request's body has ended with a
     * reset of the stream. The JDK client sends the body after the header block, on a thread of its own, and when the
     * reset overtakes the body it reports {@code RST_STREAM received} in place of the 401 (the next test holds the
     * body back to show exactly that). A request that ends with its header block leaves nothing to overtake. The
     * accepted credential keeps its statement, which the server reads before it answers, and one more request shows
     * that the accepted credential is not refused for coming without a body: every 401 here answers the credential.
     */
    @Test
    void aCaseVariantIsRefusedOnTheHttp2ConnectionThatAcceptedTheCredential() throws Exception {
        for (Scheme scheme : Scheme.values()) {
            String accepted = scheme.credential();
            // Java 17's HttpClient is not closeable.
            var client = HttpClient.newBuilder()
                    .sslContext(trust)
                    .version(HttpClient.Version.HTTP_2)
                    .build();
            for (String variant : caseVariants(accepted)) {
                for (var expected : List.of(200, 401, 200, 401)) {
                    var response = client.send(
                            expected == 200
                                    ? http2Request(accepted, HttpRequest.BodyPublishers.ofString(body()))
                                    : http2Request(variant, HttpRequest.BodyPublishers.noBody()),
                            ofString());
                    assertEquals(HttpClient.Version.HTTP_2, response.version());
                    assertEquals(expected, response.statusCode(), scheme + ": " + response.body());
                }
            }
            var withoutBody = client.send(http2Request(accepted, HttpRequest.BodyPublishers.noBody()), ofString());
            assertNotEquals(
                    401,
                    withoutBody.statusCode(),
                    scheme + ": the accepted credential was refused for having no body: " + withoutBody.body());
        }
    }

    /**
     * The same refusal with the request's body held back until the answer is there: the header block has been sent,
     * the body has not. The accepted credential is answered once its body arrives. A case variant is never admitted:
     * the server answers 401 on the header block and, the body not having ended, resets the stream (Jetty 12.1 sends
     * {@code RST_STREAM} with the code {@code CANCEL} for unconsumed request content, as it does in Neo4j). Which of
     * the two the client reports is the client's choice; the JDK client reports the reset while it still has body to
     * send. Either is a refusal; an answer with another status is not. Each refused request also writes exactly one
     * failed authentication to the security log, which an admitted one would not.
     */
    @Test
    void aCaseVariantIsNeverAdmittedOnHttp2WhileItsRequestBodyIsStillToCome() throws Exception {
        try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", PASSWORD));
                var system = admin.session(SessionConfig.forDatabase("system"))) {
            long failures = deliveredFailedAuthentications(system).failures();
            for (Scheme scheme : Scheme.values()) failures = refuseWithBodyHeldBack(scheme, system, failures);
        }
    }

    /** The refusals of {@code scheme}'s case variants; returns the failed authentications now in the security log. */
    private static long refuseWithBodyHeldBack(Scheme scheme, Session system, long failures) throws Exception {
        String accepted = scheme.credential();
        // Java 17's HttpClient is not closeable.
        var client = HttpClient.newBuilder()
                .sslContext(trust)
                .version(HttpClient.Version.HTTP_2)
                .build();
        {
            try {
                for (String variant : caseVariants(accepted)) {
                    var admittedBody = new WithheldBody();
                    var admitted = client.sendAsync(
                            http2Request(accepted, HttpRequest.BodyPublishers.fromPublisher(admittedBody)), ofString());
                    admittedBody.awaitDemand();
                    admittedBody.deliver();
                    assertEquals(
                            200,
                            admitted.get(WaitLimit.SECONDS, TimeUnit.SECONDS).statusCode(),
                            scheme + ": the accepted credential");

                    var refusedBody = new WithheldBody();
                    var refused = client.sendAsync(
                            http2Request(variant, HttpRequest.BodyPublishers.fromPublisher(refusedBody)), ofString());
                    refusedBody.awaitDemand();
                    try {
                        // The security-log count below, not this wait, shows that the variant was refused: a
                        // variant the server admitted would log a successful authentication, and would wait for
                        // the withheld body until Jetty's idle timeout (30 seconds, Neo4j sets none of its own)
                        // ended the stream with a reset that this catch would accept. The wait is therefore the
                        // load-tolerant WaitLimit, as every other wait here.
                        var response = refused.get(WaitLimit.SECONDS, TimeUnit.SECONDS);
                        assertEquals(401, response.statusCode(), scheme + ": " + response.body());
                    } catch (ExecutionException reset) {
                        assertInstanceOf(IOException.class, reset.getCause(), scheme + ": a case variant");
                        assertTrue(
                                reset.getCause().getMessage().contains("RST_STREAM"),
                                scheme + ": neither a 401 nor a stream reset: " + reset.getCause());
                    }
                    var delivered = deliveredFailedAuthentications(system);
                    assertEquals(
                            ++failures,
                            delivered.failures(),
                            scheme + ": one failed authentication in the security log per refused request; "
                                    + "authentication health once every event was settled: " + delivered.health());
                }
            } finally {
                // Java 17's API cannot close the client, so it is ended here. A Java 21 client's close() would,
                // after a reset that arrived before the request's body had ended, return only when the server ends
                // the idle connection, 30 seconds later; shutdownNow() ends it at once.
                shutdownNow(client);
            }
        }
        return failures;
    }

    /**
     * Ends the client's connections at once where the runtime can ({@code HttpClient.shutdownNow()}, Java 21 and
     * later; this module compiles for Java 17, whose API has no way to end a client). On Java 17 the JDK ends a client
     * that is no longer reachable.
     */
    private static void shutdownNow(HttpClient client) throws ReflectiveOperationException {
        java.lang.reflect.Method shutdownNow;
        try {
            shutdownNow = HttpClient.class.getMethod("shutdownNow");
        } catch (NoSuchMethodException java17) {
            return;
        }
        shutdownNow.invoke(client);
    }

    /**
     * The failed authentications in the security log once every authentication event recorded so far has been
     * delivered to it (the server records each before it answers, and writes it to the log on a thread of its own),
     * with the {@code authenticationHealth()} row that showed it: its {@code dropped} count tells a refusal the log
     * never received from one it did.
     */
    private static Delivered deliveredFailedAuthentications(Session system) throws Exception {
        var last = new org.neo4j.driver.Record[1];
        WaitLimit.until(
                "every authentication event recorded so far is delivered",
                () -> {
                    var health = system.run("CALL dozerdb.security.authenticationHealth()")
                            .single();
                    last[0] = health;
                    long observed = health.get("observed").asLong();
                    long settled = health.get("appended").asLong()
                            + health.get("dropped").asLong();
                    return settled == observed;
                },
                () -> "authentication events still undelivered: " + last[0]);
        return new Delivered(log.matching("action=AUTHENTICATION_FAILURE").size(), last[0]);
    }

    /** The failed authentications in the security log, and the health row that showed every event settled. */
    private record Delivered(long failures, org.neo4j.driver.Record health) {}

    private static HttpResponse.BodyHandler<String> ofString() {
        return HttpResponse.BodyHandlers.ofString();
    }

    /** A request to the transactional endpoint for the client's HTTP/2 connection. */
    private static HttpRequest http2Request(String authorization, HttpRequest.BodyPublisher body) {
        return HttpRequest.newBuilder(server.httpsURI().resolve("/db/neo4j/tx/commit"))
                .header("Authorization", authorization)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(body)
                .build();
    }

    /**
     * A request body the client asks for after it has sent the header block and that reaches it only when the test
     * delivers it, so the test decides whether the server has the body when it answers.
     */
    private static final class WithheldBody implements Flow.Publisher<ByteBuffer> {
        private final CountDownLatch demand = new CountDownLatch(1);
        private volatile Flow.Subscriber<? super ByteBuffer> subscriber;

        @Override
        public void subscribe(Flow.Subscriber<? super ByteBuffer> subscriber) {
            this.subscriber = subscriber;
            subscriber.onSubscribe(new Flow.Subscription() {
                @Override
                public void request(long count) {
                    demand.countDown();
                }

                @Override
                public void cancel() {}
            });
        }

        /** Returns once the client wants the body, which it does after the header block is on its way. */
        void awaitDemand() throws InterruptedException {
            assertTrue(demand.await(WaitLimit.SECONDS, TimeUnit.SECONDS), "the client never asked for the body");
        }

        void deliver() {
            subscriber.onNext(ByteBuffer.wrap(body().getBytes(StandardCharsets.UTF_8)));
            subscriber.onComplete();
        }
    }

    /** How a request authenticates, and the user the server then reports for it. */
    private enum Scheme {
        BEARER("oidc-fixture:neo4j"),
        BASIC("neo4j");

        final String user;

        Scheme(String user) {
            this.user = user;
        }

        /** The {@code Authorization} header value the server accepts for this scheme. */
        String credential() throws Exception {
            return this == BASIC
                    ? "Basic "
                            + Base64.getEncoder().encodeToString(("neo4j:" + PASSWORD).getBytes(StandardCharsets.UTF_8))
                    : "Bearer " + provider.token("neo4j", List.of("/db-service"));
        }
    }

    private enum Transport {
        HTTP,
        HTTPS
    }

    /**
     * The header value with the case of one letter changed, three times: its last letter, the first letter of its
     * last part (a token's signature) and a letter in the middle. Each is another password or another signature.
     */
    private static List<String> caseVariants(String value) {
        int signature = Math.max(value.lastIndexOf('.'), value.indexOf(' ')) + 1;
        var variants = List.of(
                otherCase(value, value.length() - 1, -1),
                otherCase(value, signature, 1),
                otherCase(value, (signature + value.length()) / 2, 1));
        for (String variant : variants) {
            assertTrue(variant.equalsIgnoreCase(value) && !variant.equals(value), "not a case-only variant");
        }
        return variants;
    }

    /** The value with the case of the first letter at or after {@code from} (in direction {@code step}) changed. */
    private static String otherCase(String value, int from, int step) {
        int index = from;
        while (!Character.isLetter(value.charAt(index))) index += step;
        char letter = value.charAt(index);
        char changed = Character.isUpperCase(letter) ? Character.toLowerCase(letter) : Character.toUpperCase(letter);
        return value.substring(0, index) + changed + value.substring(index + 1);
    }

    private static String body() {
        return "{\"statements\":[{\"statement\":\"" + STATEMENT + "\"}]}";
    }

    /** One kept-alive HTTP/1.1 connection to the transactional endpoint; every request is sent on it in turn. */
    private static final class Connection implements AutoCloseable {
        private final Socket socket;
        private final URI base;

        Connection(Transport transport) throws Exception {
            boolean tls = transport == Transport.HTTPS;
            base = tls ? server.httpsURI() : server.httpURI();
            socket = tls
                    ? trust.getSocketFactory().createSocket(base.getHost(), base.getPort())
                    : new Socket(base.getHost(), base.getPort());
            socket.setSoTimeout((int) WaitLimit.MILLIS);
        }

        void expectAccepted(String authorization, String user) throws IOException {
            var response = send(authorization);
            assertEquals(200, response.status, response.body);
            assertTrue(response.body.contains("\"" + user + "\""), response.body);
            assertTrue(response.body.contains("\"errors\":[]"), response.body);
        }

        void expectRefused(String authorization) throws IOException {
            var response = send(authorization);
            assertEquals(401, response.status, "a case variant of a credential was admitted: " + response.body);
            assertTrue(response.body.contains("Neo.ClientError.Security.Unauthorized"), response.body);
        }

        private Response send(String authorization) throws IOException {
            String body = body();
            socket.getOutputStream()
                    .write(("POST /db/neo4j/tx/commit HTTP/1.1\r\nHost: " + base.getHost() + ":" + base.getPort()
                                    + "\r\nAuthorization: " + authorization
                                    + "\r\nContent-Type: application/json\r\nAccept: application/json"
                                    + "\r\nContent-Length: " + body.length() + "\r\n\r\n" + body)
                            .getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            var input = socket.getInputStream();
            String statusLine = line(input);
            assertNotNull(statusLine, "the server closed the connection instead of answering on it");
            int status = Integer.parseInt(statusLine.split(" ")[1]);
            int length = -1;
            boolean chunked = false;
            for (String header = line(input); header != null && !header.isEmpty(); header = line(input)) {
                String lower = header.toLowerCase(Locale.ROOT);
                if (lower.startsWith("content-length:"))
                    length = Integer.parseInt(header.substring(15).strip());
                if (lower.startsWith("transfer-encoding:") && lower.contains("chunked")) chunked = true;
                assertFalse(
                        lower.startsWith("connection:") && lower.contains("close"),
                        "the server ends the connection, so the next request would not share it");
            }
            var content = new ByteArrayOutputStream();
            if (chunked) {
                for (int size = chunkSize(input); size > 0; size = chunkSize(input)) {
                    content.write(input.readNBytes(size));
                    line(input);
                }
                line(input);
            } else {
                assertTrue(length >= 0, "a response without a length cannot be followed by another on its connection");
                content.write(input.readNBytes(length));
            }
            return new Response(status, content.toString(StandardCharsets.UTF_8));
        }

        private static int chunkSize(InputStream input) throws IOException {
            String size = line(input);
            assertNotNull(size, "the response ended inside its body");
            return Integer.parseInt(size.split(";")[0].strip(), 16);
        }

        /** One CRLF-terminated line without its terminator, or null at the end of the stream. */
        private static String line(InputStream input) throws IOException {
            var line = new ByteArrayOutputStream();
            for (int read = input.read(); read != '\n'; read = input.read()) {
                if (read < 0) return null;
                if (read != '\r') line.write(read);
            }
            return line.toString(StandardCharsets.ISO_8859_1);
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    private record Response(int status, String body) {}

    /** A context that trusts exactly the certificate the server's HTTPS policy presents (the harness writes it). */
    private static SSLContext trustOf(Neo4j server) throws Exception {
        var https = SslPolicyConfig.forScope(SslPolicyScope.HTTPS);
        Path file = server.config()
                .get(https.base_directory)
                .resolve(server.config().get(https.public_certificate));
        java.security.cert.Certificate certificate;
        try (var input = Files.newInputStream(file)) {
            certificate =
                    java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(input);
        }
        var trusted = KeyStore.getInstance(KeyStore.getDefaultType());
        trusted.load(null, null);
        trusted.setCertificateEntry("server", certificate);
        var managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        managers.init(trusted);
        var context = SSLContext.getInstance("TLS");
        context.init(null, managers.getTrustManagers(), null);
        return context;
    }
}
