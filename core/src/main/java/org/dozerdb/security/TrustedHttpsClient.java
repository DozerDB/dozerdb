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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManagerFactory;

/**
 * Transport for explicitly configured identity-provider discovery and JWKS endpoints. Redirects and plaintext
 * are refused; JDK PKIX and HTTPS hostname verification always apply. An optional PEM CA bundle replaces the JVM
 * roots for this client only. Changes to that bundle require constructing a new client. This does not validate
 * OIDC issuers, tokens or database roles; the identity provider admission layer owns those decisions.
 */
public final class TrustedHttpsClient implements AutoCloseable {
    private final HttpClient client;
    /** Runs the client's callbacks. The Java 17 client has no close; ending these threads is this class's close. */
    private final ExecutorService executor = Executors.newCachedThreadPool(runnable -> {
        var thread = new Thread(runnable, "dozer-oidc-https");
        thread.setDaemon(true);
        return thread;
    });

    private final Duration timeout;
    private final int maxBytes;

    public TrustedHttpsClient() throws IOException, GeneralSecurityException {
        this(null, Duration.ofSeconds(10), 1024 * 1024);
    }

    public TrustedHttpsClient(Path caBundle, Duration timeout, int maxBytes)
            throws IOException, GeneralSecurityException {
        if (timeout == null
                || timeout.isNegative()
                || timeout.isZero()
                || timeout.compareTo(Duration.ofMinutes(1)) > 0
                || maxBytes < 1
                || maxBytes > 16 * 1024 * 1024) {
            throw new IllegalArgumentException(
                    "Provider transport requires a positive deadline <= 1 minute and response limit <= 16 MiB");
        }
        if (Boolean.getBoolean("jdk.internal.httpclient.disableHostnameVerification")) {
            throw new IllegalArgumentException("HTTPS hostname verification must not be disabled");
        }
        this.timeout = timeout;
        this.maxBytes = maxBytes;
        var parameters = new SSLParameters();
        parameters.setEndpointIdentificationAlgorithm("HTTPS");
        parameters.setProtocols(new String[] {"TLSv1.3", "TLSv1.2"});
        var builder = HttpClient.newBuilder()
                .executor(executor)
                .connectTimeout(timeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .sslParameters(parameters);
        if (caBundle != null) {
            KeyStore roots = KeyStore.getInstance(KeyStore.getDefaultType());
            roots.load(null, null);
            try (var input = Files.newInputStream(caBundle)) {
                var certificates = CertificateFactory.getInstance("X.509").generateCertificates(input);
                if (certificates.isEmpty()) {
                    throw new GeneralSecurityException("Provider CA bundle is empty");
                }
                int index = 0;
                for (var certificate : certificates) {
                    var ca = (X509Certificate) certificate;
                    ca.checkValidity();
                    if (ca.getBasicConstraints() < 0) {
                        throw new GeneralSecurityException("Provider trust bundle must contain CA certificates");
                    }
                    roots.setCertificateEntry("ca-" + index++, ca);
                }
            }
            var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trust.init(roots);
            var context = SSLContext.getInstance("TLS");
            context.init(null, trust.getTrustManagers(), null);
            builder.sslContext(context);
        }
        client = builder.build();
    }

    public byte[] get(URI endpoint) throws IOException, InterruptedException {
        var response = fetch(endpoint, null);
        if (response.status() != 200) {
            throw new IOException("Provider HTTP status " + response.status() + "; redirects are not followed");
        }
        return response.body();
    }

    /** A bounded provider answer; the caller decides what each status means. */
    public record Response(int status, String contentType, byte[] body) {}

    /**
     * One GET with an optional {@code Authorization} header value, for example a verified access token presented to
     * the provider's own UserInfo endpoint. The header value is never logged or included in an exception.
     */
    public Response fetch(URI endpoint, String authorization) throws IOException, InterruptedException {
        if (!"https".equalsIgnoreCase(endpoint.getScheme())
                || endpoint.getHost() == null
                || endpoint.getUserInfo() != null
                || endpoint.getFragment() != null) {
            throw new IllegalArgumentException(
                    "Identity-provider endpoint must be an HTTPS URL without userinfo or fragment");
        }
        var builder = HttpRequest.newBuilder(endpoint).timeout(timeout).GET();
        if (authorization != null) builder.header("Authorization", authorization);
        var request = builder.build();
        var pending = client.sendAsync(request, ignored -> new LimitedBody(maxBytes));
        try {
            // The deadline includes the complete body, including a peer that sends headers and then stalls.
            var response = pending.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
            return new Response(
                    response.statusCode(),
                    response.headers().firstValue("Content-Type").orElse(""),
                    response.body());
        } catch (TimeoutException e) {
            pending.cancel(true);
            throw new IOException("Provider response deadline exceeded", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException io) {
                throw io;
            }
            throw new IOException("Provider HTTPS request failed", e.getCause());
        } catch (InterruptedException e) {
            pending.cancel(true);
            throw e;
        }
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }

    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final int limit;
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private Flow.Subscription subscription;

        LimitedBody(int limit) {
            this.limit = limit;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(1);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            for (var buffer : buffers) {
                int size = buffer.remaining();
                if (size > limit - bytes.size()) {
                    subscription.cancel();
                    result.completeExceptionally(new IOException("Provider response limit exceeded"));
                    return;
                }
                byte[] chunk = new byte[size];
                buffer.get(chunk);
                bytes.writeBytes(chunk);
            }
            subscription.request(1);
        }

        @Override
        public void onError(Throwable failure) {
            result.completeExceptionally(failure);
        }

        @Override
        public void onComplete() {
            result.complete(bytes.toByteArray());
        }
    }
}
