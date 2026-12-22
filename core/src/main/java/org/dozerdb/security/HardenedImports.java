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

import inet.ipaddr.IPAddressString;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLConnection;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocketFactory;
import org.neo4j.configuration.Config;
import org.neo4j.configuration.DozerDbSettings;
import org.neo4j.configuration.GraphDatabaseInternalSettings;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.csv.reader.CharReadable;
import org.neo4j.csv.reader.Readables;
import org.neo4j.exceptions.LoadExternalResourceException;
import org.neo4j.graphdb.security.URLAccessValidationError;
import org.neo4j.internal.kernel.api.security.AbstractSecurityLog;
import org.neo4j.internal.kernel.api.security.SecurityAuthorizationHandler;
import org.neo4j.internal.kernel.api.security.SecurityContext;
import org.neo4j.kernel.impl.security.FileURIAccessRule;
import org.neo4j.kernel.impl.security.URIAccessRules;
import org.neo4j.kernel.impl.security.WebURLAccessRule;
import org.neo4j.logging.InternalLog;

/**
 * The hardened profile's limits on what Cypher can fetch. Web imports cannot reach loopback, link-local or private
 * addresses unless the operator sets Neo4j's address blocklist explicitly, and every address a fetch connects to is
 * checked, redirects included. File imports stay under the import directory by real path at read time. Without the
 * profile Neo4j's own rules apply unchanged.
 */
public final class HardenedImports {
    /**
     * Addresses that name this host, its links or a network that is not the public internet: "this network" and
     * unspecified, private use, shared address space, loopback, link-local (which holds the cloud metadata endpoints),
     * IETF protocol assignments, benchmarking, NAT64 well-known and local-use prefixes (which reach any IPv4 address,
     * private ones included), IPv6
     * unique local and the deprecated IPv6 site-local.
     */
    static final List<IPAddressString> PRIVATE_RANGES = Stream.of(
                    "0.0.0.0/8",
                    "10.0.0.0/8",
                    "100.64.0.0/10",
                    "127.0.0.0/8",
                    "169.254.0.0/16",
                    "172.16.0.0/12",
                    "192.0.0.0/24",
                    "192.168.0.0/16",
                    "198.18.0.0/15",
                    "::/128",
                    "::1/128",
                    "64:ff9b::/96",
                    "64:ff9b:1::/48",
                    "fc00::/7",
                    "fe80::/10",
                    "fec0::/10")
            .map(IPAddressString::new)
            .toList();

    /**
     * This host ("this network", unspecified and loopback) and link-local, IPv4 and IPv6: what an explicit blocklist
     * in the profile is expected to keep. Each range must sit inside one listed range; two narrower entries that
     * together cover it still warn.
     */
    static final List<IPAddressString> HOST_AND_LINK = Stream.of(
                    "0.0.0.0/8", "::/128", "127.0.0.0/8", "::1/128", "169.254.0.0/16", "fe80::/10")
            .map(IPAddressString::new)
            .toList();

    private static final String BLOCKLIST = GraphDatabaseInternalSettings.cypher_ip_blocklist.name();
    private static final int REDIRECT_LIMIT = 10;
    private static final Set<Integer> REDIRECTS = Set.of(300, 301, 302, 303, 305, 307);

    private HardenedImports() {}

    /**
     * In the hardened profile, gives the blocklist the private ranges unless the configuration sets it, so that
     * Neo4j's own check (which the procedure URL checker calls) and the rules of {@link #accessRules} read the same
     * value. A blocklist the configuration sets is kept, with a warning in both logs when it leaves loopback or
     * link-local addresses open. Runs before {@link #accessRules}.
     */
    public static void applyBlocklistDefault(Config config, InternalLog log, InternalLog userLog) {
        if (!config.get(DozerDbSettings.security_hardened)) {
            return;
        }
        if (!config.isExplicitlySet(GraphDatabaseInternalSettings.cypher_ip_blocklist)) {
            config.setIfNotSet(GraphDatabaseInternalSettings.cypher_ip_blocklist, PRIVATE_RANGES);
            return;
        }
        var configured = config.get(GraphDatabaseInternalSettings.cypher_ip_blocklist);
        var open = HOST_AND_LINK.stream()
                .filter(range -> configured.stream().noneMatch(listed -> listed.contains(range)))
                .map(IPAddressString::toString)
                .toList();
        if (!open.isEmpty()) {
            String warning = BLOCKLIST + " is set explicitly and does not block " + String.join(", ", open)
                    + ": imports can reach this host or its links, including the cloud metadata endpoints. Add the"
                    + " ranges, or remove the setting to use the default of " + DozerDbSettings.security_hardened.name()
                    + ".";
            log.warn(warning);
            userLog.warn(warning);
        }
    }

    /**
     * The access rules for LOAD CSV and the procedure URL checker: Neo4j's own without the hardened profile, and the
     * checked rules below with it.
     */
    public static URIAccessRules accessRules(AbstractSecurityLog securityLog, Config config) {
        return accessRules(securityLog, config, InetAddress::getAllByName);
    }

    /** @param resolver how the address check resolves a host name; the JDK's resolver unless the host embeds another */
    public static URIAccessRules accessRules(AbstractSecurityLog securityLog, Config config, Resolver resolver) {
        if (!config.get(DozerDbSettings.security_hardened)) {
            return new URIAccessRules(securityLog, config);
        }
        return new URIAccessRules(
                securityLog, new CheckedWeb(config, resolver, securityLog), new ConfinedFiles(config, securityLog));
    }

    /**
     * A refused import is a security event: the user and connection reach the security log as a denial. The
     * message is fixed, since the refused address or path is the client's own input.
     */
    private static void refused(AbstractSecurityLog securityLog, SecurityContext context) {
        if (securityLog == null || context == null) return;
        try {
            if (securityLog instanceof ProviderSecurityLog provider) provider.importRefused(context);
            else
                securityLog.error(
                        AbstractSecurityLog.ContextInfo.from(context),
                        "Import refused by " + DozerDbSettings.security_hardened.name());
        } catch (RuntimeException unwritten) {
            // The log never changes the refusal.
        }
    }

    private static boolean blocked(List<IPAddressString> ranges, InetAddress address) {
        var text = address.getHostAddress();
        int zone = text.indexOf('%');
        var candidate = new IPAddressString(zone < 0 ? text : text.substring(0, zone));
        return ranges.stream().anyMatch(range -> range.contains(candidate));
    }

    // This message, "Redirect limit exceeded" and the null-location message match Neo4j's WebURLAccessRule, so that
    // a client sees the same errors in both profiles.
    private static String refusal(InetAddress address) {
        return "access to " + address + " is blocked via the configuration property " + BLOCKLIST;
    }

    /**
     * Resolves a host name to every address it has, for the address check. The server uses the JDK's resolver
     * unless trusted host code supplies another as an external dependency; this is the seam a test uses to make a
     * name resolve differently for the check and for the connection.
     */
    public interface Resolver {
        InetAddress[] addresses(String host) throws UnknownHostException;
    }

    /**
     * Web imports whose every connection goes to an address that was checked against the blocklist. Each connection
     * gets Neo4j's import timeouts ({@link #CONNECTION_TIMEOUT} to connect, {@link #READ_TIMOUT} to read) before it
     * is made; Neo4j has no setting for them.
     */
    static final class CheckedWeb extends WebURLAccessRule {
        private final Config config;
        private final Resolver resolver;
        private final SSLSocketFactory sockets;

        private final AbstractSecurityLog securityLog;

        CheckedWeb(Config config) {
            this(config, InetAddress::getAllByName, null);
        }

        CheckedWeb(Config config, AbstractSecurityLog securityLog) {
            this(config, InetAddress::getAllByName, securityLog);
        }

        CheckedWeb(Config config, Resolver resolver) {
            this(config, resolver, null);
        }

        CheckedWeb(Config config, Resolver resolver, AbstractSecurityLog securityLog) {
            super(config);
            this.securityLog = securityLog;
            this.config = config;
            this.resolver = resolver;
            this.sockets = new CheckedSockets(() -> config.get(GraphDatabaseInternalSettings.cypher_ip_blocklist), () ->
                    (SSLSocketFactory) SSLSocketFactory.getDefault());
        }

        @Override
        public CharReadable getReader(URL url, SecurityAuthorizationHandler authorization, SecurityContext context)
                throws URLAccessValidationError {
            try {
                var connection = validate(url, authorization, context);
                InputStream stream = connection.getInputStream();
                if ("gzip".equals(connection.getContentEncoding())) {
                    stream = new GZIPInputStream(stream);
                } else if ("deflate".equals(connection.getContentEncoding())) {
                    stream = new InflaterInputStream(stream);
                }
                return Readables.wrap(stream, url.toString(), StandardCharsets.UTF_8, 0, null);
            } catch (IOException unreadable) {
                throw LoadExternalResourceException.couldNotLoadExternalResource(String.valueOf(url), unreadable);
            }
        }

        /** Follows redirects itself, at most ten, never to another scheme, checking each hop before connecting. */
        @Override
        public URLConnection validate(URL url, SecurityAuthorizationHandler authorization, SecurityContext context)
                throws URLAccessValidationError, IOException {
            try {
                return checked(url, authorization, context);
            } catch (URLAccessValidationError | LoadExternalResourceException refused) {
                refused(securityLog, context);
                throw refused;
            } catch (IOException failed) {
                // Every connection of this import is made above, so a socket's refusal belongs to the user whose
                // URL is being checked here; the socket itself knows no user.
                if (refusedAtConnect(failed)) refused(securityLog, context);
                throw failed;
            }
        }

        private static boolean refusedAtConnect(Throwable failure) {
            for (int depth = 0; failure != null && depth < 16; depth++, failure = failure.getCause())
                if (failure instanceof RefusedAtConnect) return true;
            return false;
        }

        private URLConnection checked(URL url, SecurityAuthorizationHandler authorization, SecurityContext context)
                throws URLAccessValidationError, IOException {
            var current = url;
            for (int hop = 0; hop <= REDIRECT_LIMIT; hop++) {
                var connection = connect(current, authorization, context);
                if (!(connection instanceof HttpURLConnection http)) {
                    return connection;
                }
                http.setRequestProperty("User-Agent", LOAD_CSV_USER_AGENT_PREFIX + userAgent());
                http.setInstanceFollowRedirects(false);
                http.connect();
                if (!REDIRECTS.contains(http.getResponseCode())) {
                    return http;
                }
                var location = http.getHeaderField("Location");
                http.disconnect();
                if (location == null) {
                    throw new IOException("URL responded with a redirect but the location header was null");
                }
                URL next;
                try {
                    next = current.toURI().resolve(location).toURL();
                } catch (URISyntaxException | IllegalArgumentException invalid) {
                    throw new IOException("URL responded with a redirect to an invalid location", invalid);
                }
                if (!next.getProtocol().equalsIgnoreCase(current.getProtocol())) {
                    throw LoadExternalResourceException.failedToAccessResource(current);
                }
                current = next;
            }
            throw new URLAccessValidationError("Redirect limit exceeded");
        }

        /**
         * Refuses a host with any blocked address, then opens a connection that can only reach a checked one: http and
         * ftp go to the resolved address itself; https keeps its host name for the certificate check, so its socket
         * checks the address it is about to connect to.
         */
        private URLConnection connect(URL url, SecurityAuthorizationHandler authorization, SecurityContext context)
                throws URLAccessValidationError, IOException {
            var host = url.getHost();
            if (host == null || host.isEmpty()) {
                throw new URLAccessValidationError("Unable to verify access to URL " + url + ": it names no host");
            }
            var ranges = config.get(GraphDatabaseInternalSettings.cypher_ip_blocklist);
            var addresses = resolver.addresses(host);
            for (var address : addresses) {
                if (blocked(ranges, address)) {
                    throw new URLAccessValidationError(refusal(address));
                }
            }
            try {
                authorization.assertLoadAllowed(context, url.toURI(), addresses[0]);
            } catch (URISyntaxException invalid) {
                throw new URLAccessValidationError(
                        "Unable to verify access to " + host + ". Cause: " + invalid.getMessage());
            }
            if (url.getProtocol().equalsIgnoreCase("https")) {
                if (!(url.openConnection() instanceof HttpsURLConnection https)) {
                    throw new IOException("No checked connection is available for " + url);
                }
                https.setSSLSocketFactory(sockets);
                return timed(https);
            }
            var literal = addresses[0] instanceof Inet6Address
                    ? "[" + addresses[0].getHostAddress() + "]"
                    : addresses[0].getHostAddress();
            var connection = substituteHostByIP(url, literal).openConnection();
            if (connection instanceof HttpURLConnection http) {
                http.setRequestProperty("Host", host);
            }
            return timed(connection);
        }

        /** Neo4j sets these after the connection is made; here they also bound making it. */
        private static URLConnection timed(URLConnection connection) {
            connection.setConnectTimeout(CONNECTION_TIMEOUT);
            connection.setReadTimeout(READ_TIMOUT);
            return connection;
        }
    }

    /** The refusal of {@link CheckedSockets}, told apart from a connection that merely failed. */
    static final class RefusedAtConnect extends IOException {
        RefusedAtConnect(String message) {
            super(message);
        }
    }

    /**
     * Creates the sockets of an https fetch. The address is checked when the socket connects, after the name has been
     * resolved for that connection, so a name that resolves differently between the check and the connection (DNS
     * rebinding) cannot reach a blocked address. Every other way of obtaining a socket is checked as well.
     */
    static final class CheckedSockets extends SSLSocketFactory {
        private final Supplier<List<IPAddressString>> ranges;
        private final Supplier<SSLSocketFactory> tls;

        CheckedSockets(Supplier<List<IPAddressString>> ranges, Supplier<SSLSocketFactory> tls) {
            this.ranges = ranges;
            this.tls = tls;
        }

        private InetAddress checked(InetAddress address) throws IOException {
            if (address == null) {
                throw new RefusedAtConnect("The address of an import connection is unknown, so it cannot be checked");
            }
            if (blocked(ranges.get(), address)) {
                throw new RefusedAtConnect(refusal(address));
            }
            return address;
        }

        @Override
        public Socket createSocket() {
            return new Socket() {
                @Override
                public void connect(SocketAddress endpoint) throws IOException {
                    connect(endpoint, 0);
                }

                @Override
                public void connect(SocketAddress endpoint, int timeout) throws IOException {
                    checked(endpoint instanceof InetSocketAddress internet ? internet.getAddress() : null);
                    super.connect(endpoint, timeout);
                }
            };
        }

        @Override
        public Socket createSocket(Socket connected, String host, int port, boolean autoClose) throws IOException {
            checked(connected.getInetAddress());
            return tls.get().createSocket(connected, host, port, autoClose);
        }

        @Override
        public Socket createSocket(String host, int port) throws IOException {
            return createSocket(InetAddress.getByName(host), port);
        }

        @Override
        public Socket createSocket(String host, int port, InetAddress local, int localPort) throws IOException {
            return createSocket(InetAddress.getByName(host), port, local, localPort);
        }

        @Override
        public Socket createSocket(InetAddress address, int port) throws IOException {
            return tls.get().createSocket(checked(address), port);
        }

        @Override
        public Socket createSocket(InetAddress address, int port, InetAddress local, int localPort) throws IOException {
            return tls.get().createSocket(checked(address), port, local, localPort);
        }

        @Override
        public String[] getDefaultCipherSuites() {
            return tls.get().getDefaultCipherSuites();
        }

        @Override
        public String[] getSupportedCipherSuites() {
            return tls.get().getSupportedCipherSuites();
        }
    }

    /**
     * File imports confined to the import directory by real path, resolved when the file is read: a link inside the
     * directory, whenever it was created, cannot lead out of it, and the directory itself must still be where the
     * startup check found it. The file is then opened by its real path.
     */
    static final class ConfinedFiles extends FileURIAccessRule {
        private static final String ROOT = GraphDatabaseSettings.load_csv_file_url_root.name();
        private final Config config;
        /** Where the import directory was at startup, or null when file imports are switched off. */
        private final Path startupRoot;

        private final AbstractSecurityLog securityLog;

        ConfinedFiles(Config config) {
            this(config, null);
        }

        ConfinedFiles(Config config, AbstractSecurityLog securityLog) {
            super(config);
            this.securityLog = securityLog;
            this.config = config;
            this.startupRoot = config.get(GraphDatabaseSettings.allow_file_urls)
                    ? HardenedConnectors.realPath(
                            config.get(GraphDatabaseSettings.load_csv_file_url_root), ROOT + " to be resolvable")
                    : null;
        }

        @Override
        public URI validate(URI uri, SecurityAuthorizationHandler authorization, SecurityContext context)
                throws URLAccessValidationError {
            try {
                return confined(uri, authorization, context);
            } catch (URLAccessValidationError refused) {
                refused(securityLog, context);
                throw refused;
            }
        }

        private URI confined(URI uri, SecurityAuthorizationHandler authorization, SecurityContext context)
                throws URLAccessValidationError {
            var validated = super.validate(uri, authorization, context);
            var scheme = validated.getScheme();
            if (scheme == null || !scheme.toLowerCase(Locale.ROOT).equals("file")) {
                return validated;
            }
            var requested = Path.of(validated);
            if (!Files.exists(requested, LinkOption.NOFOLLOW_LINKS)) {
                // Refused here with the error Neo4j's reader gives a missing file, so that a name that was never
                // resolved is never opened (a link created in between would be followed).
                throw LoadExternalResourceException.couldNotLoadExternalResource(
                        String.valueOf(uri), new NoSuchFileException(requested.toString()));
            }
            Path root;
            Path target;
            try {
                root = config.get(GraphDatabaseSettings.load_csv_file_url_root).toRealPath();
                target = requested.toRealPath();
            } catch (IOException unresolved) {
                throw new URLAccessValidationError(
                        "file URL cannot be resolved inside the import directory " + ROOT, unresolved);
            }
            if (!root.equals(startupRoot)) {
                throw new URLAccessValidationError("the import directory " + ROOT
                        + " is no longer the directory it was when the server started; "
                        + DozerDbSettings.security_hardened.name() + " refuses file imports until a restart");
            }
            if (!target.startsWith(root)) {
                throw new URLAccessValidationError("file URL leads outside the import directory " + ROOT
                        + " through a link; " + DozerDbSettings.security_hardened.name()
                        + " confines file imports to it by real path");
            }
            return target.toUri();
        }
    }
}
