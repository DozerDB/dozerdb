# Verified TLS and the hardened connector profile

`dbms.security.hardened=true` enables startup checks for authenticated, encrypted
client connectors. It defaults to `false` for compatibility. This is a transport
profile: it does not establish database roles, secure arbitrary installed JVM
code, harden operating-system permissions, or certify a cryptographic module.
TLS certificate client authentication and database authentication are separate.

This page covers the 5.26 line. For a standalone server, configure:

```properties
dbms.security.hardened=true
dbms.security.auth_enabled=true
server.http.enabled=false
server.https.enabled=true
server.bolt.enabled=true
server.bolt.tls_level=REQUIRED
dbms.routing.enabled=false
server.directories.import=import

dbms.ssl.policy.bolt.enabled=true
dbms.ssl.policy.bolt.base_directory=certificates/bolt
dbms.ssl.policy.bolt.client_auth=NONE
dbms.ssl.policy.bolt.trust_all=false
dbms.ssl.policy.bolt.trust_expired=false
dbms.ssl.policy.bolt.verify_hostname=true

dbms.ssl.policy.https.enabled=true
dbms.ssl.policy.https.base_directory=certificates/https
dbms.ssl.policy.https.client_auth=NONE
dbms.ssl.policy.https.trust_all=false
dbms.ssl.policy.https.trust_expired=false
dbms.ssl.policy.https.verify_hostname=true
```

Each policy directory needs `private.key`, `public.crt` containing the leaf
certificate and intermediate chain, and `trusted` and `revoked` directories.
Protect private keys with operating-system ownership and permissions. The
certificate SAN must match the actual advertised hostname. Configure the listen
and advertised addresses for your deployment. These settings retain the names
in the Neo4j Operations Manual 5.26, “SSL framework” and “Configuration
settings”.

Clients must independently trust the issuing CA and verify certificate hostname,
chain and validity. `verify_hostname` on a server policy does not force a client
to verify the server. Do not use driver trust-all modes. A Browser needs the CA
in its own platform trust configuration; a JVM truststore does not install it
in a Browser. Keep Browser origins, advertised Bolt hostnames and certificate
SANs consistent.

## Routes and restrictions

| Route | Hardened connector profile |
| --- | --- |
| Additional Bolt listen addresses | `server.bolt.additional_listen_addresses` must be empty. Additional listeners are unsupported in this profile: only the primary Bolt listener is checked. |
| Bolt TCP and WebSocket | `REQUIRED` encryption with an enabled Bolt SSL policy; database authentication remains required. |
| Browser assets, discovery, transactional HTTP API, Query API | Served on HTTPS. Plaintext HTTP must be disabled. Only `/` and `/browser.*`, or fewer paths, may bypass HTTP authentication. |
| Query API internal Bolt channel | In-process JVM channel; not a TCP listener. Query API still authenticates the caller. |
| Separate server-side routing listener | Disabled with `dbms.routing.enabled=false`, which the profile requires (the setting is `true` unless set). Driver routing (`neo4j://`) over the ordinary encrypted Bolt connector remains available. This profile does not claim cluster support. Outside the profile the listener is on by default, as in Neo4j; with authentication enabled it refuses every client authentication with `Neo.ClientError.Security.Unauthorized`. |
| Bolt Unix socket | `internal.dbms.loopback_enabled` (an internal setting) must be `false`, its default. Outside the profile, with authentication enabled, the socket authenticates like the Bolt connector and applies the caller's own role policy to the `system` database and to graph databases. Neo4j 5.26 has no setting for an authentication-free socket: `server.bolt.unix_socket_auth`, the name later Neo4j versions use, is not a setting on this line, and a configuration that carries it is refused at startup as an unknown setting, with or without the profile, as in Neo4j 5.26 (with `server.config.strict_validation.enabled=false` Neo4j ignores an unknown name with a warning; the socket still authenticates). No hidden recovery connector is provided. |
| Prometheus endpoint and Graphite destination | Disabled by default. If enabled, their addresses must be literal `127.0.0.1` or `::1`; these transports have no TLS/authentication. Remote monitoring requires a separately secured deployment boundary outside this profile. |
| Remote JVM management, agent and plugin listeners | Not managed by these connector settings. Do not enable additional listeners in this profile; installed JVM code remains trusted. |
| Unmanaged HTTP extensions | `server.unmanaged_extension_classes` must be empty. An unmanaged JAX-RS extension is installed JVM code serving its own HTTP routes with direct database access, outside the tested query routes. |
| Raw query and protocol logging | `db.logs.query.early_raw_logging_enabled`, `internal.server.bolt.protocol_logging` and `internal.server.bolt.protocol_capture` must be `false` (their defaults). Early raw query entries carry query text with its passwords before parsing. Protocol logging records every Bolt message in both directions, and with `internal.server.bolt.protocol_logging_mode=RAW` or `BOTH` the raw wire bytes. DozerDB omits the contents of every message and byte dump: requests are logged by type, replies by type with non-sensitive metadata only (the metadata key names of a `SUCCESS`, the status code, GQLSTATUS and fatal flag of a `FAILURE`), and raw byte dumps and pre-encoded `RECORD` replies by direction and size (see "Diagnostic credential protection" in [Security log](security-audit.md)). The profile still refuses protocol logging: it is an internal diagnostic, and the raw mode builds each payload's byte dump in memory before DozerDB omits it. Protocol capture writes the bytes of each connection, as they arrive and leave on the network, to a `.pcap` file per connection under `internal.server.bolt.protocol_capture_path`; it sits ahead of TLS, so on an unencrypted connection the credentials and queries are readable in the file, and on a TLS connection it holds the encrypted stream. The early raw setting is also refused at runtime through `dbms.setConfigValue`. |

Enabled SSL policies must verify hostnames, refuse trust-all and expired
certificates, and permit only TLS 1.2 and/or TLS 1.3. On Neo4j 5.26
`trust_expired` defaults to `true` and `verify_hostname` to `false`, so set
both explicitly, as above. A server whose own certificate has expired does not
start. Unsupported settings continue to fail configuration validation.

The profile cannot be disabled with `dbms.setConfigValue`. On this line the
SSL policy settings are not dynamic: a change or reset through that procedure
is refused with or without the profile, and with the profile the refusal names
it. For certificate or CA rotation, update the protected files/configuration
and restart, then reconnect with verifying clients. Confirm the new
certificate's fingerprint on each listener. This profile does not promise live
certificate rotation or revalidation of every already-established TLS
connection.

Keep intentional local HTTP/plaintext development configurations separate from
secure acceptance. Bind those convenience listeners to literal loopback addresses
and do not describe their results as hardened operation.

## Defaults that apply with or without the profile

- **The separate server-side routing listener keeps Neo4j's default.**
  `dbms.routing.enabled` is `true` unless you set it, so a listener opens on
  `server.routing.listen_address` (port 7688). With authentication enabled it
  refuses every client authentication with
  `Neo.ClientError.Security.Unauthorized`. It is not turned off by default
  because the same setting also lets the Bolt connector tell drivers that it
  routes queries on the server side (the `ssr.enabled` connection hint).
  Current drivers use that hint to cache each user's home database; without
  it, every `neo4j://` session that names no database costs an extra routing
  exchange. Driver routing itself does not use the listener: a `neo4j://`
  address on the Bolt port works either way, and the routing table it
  receives names the Bolt connector. The hardened profile requires
  `dbms.routing.enabled=false`, which closes the listener; set it outside the
  profile too if you do not want port 7688 open.
- **HTTP credentials are compared exactly.** On the HTTP and the HTTPS
  connector, every request's `Authorization` header is read as sent, whatever
  the connection carried before. A Basic credential or a bearer token that
  differs from an accepted one only in letter case is another credential and
  is refused with HTTP 401, on the connection that accepted the original as
  on a new one; and a credential is accepted on a connection that has just
  refused such a variant. The scheme word itself (`Basic`, `Bearer`) may be
  written in any case, as HTTP allows.

## Plugins and file import

Code loaded into the server (plugins, unmanaged extensions) that opens its
own transactions has full access, as in Neo4j, in this profile too; see
[code that runs inside the server](routes-imports-and-plugins.md#code-that-runs-inside-the-server).
The profile does not sandbox such code. Limit what is loaded with
`dbms.security.procedures.allowlist` and what may leave the sandbox with
`dbms.security.procedures.unrestricted`.

The profile also checks, at startup:

- Every `dbms.security.procedures.unrestricted` entry begins with a literal
  namespace, such as `apoc.*` or `gds.*`. An entry such as `*` or `*.load`
  would give every installed plugin, including one added later, unrestricted
  access.
- With `dbms.security.allow_csv_import_from_file_urls=true` (the default),
  `server.directories.import` is set explicitly to a directory that does not
  contain the installation directory and that is not, does not contain and is
  not inside any of these directories:
  - the data directory (`server.directories.data`) and the transaction-log
    directory (`server.directories.transaction.logs.root`);
  - the logs directory (`server.directories.logs`);
  - the configuration directory, which holds `neo4j.conf`: `conf` in the
    installation directory and, when the server is started with `NEO4J_CONF`
    set, the directory it names; and the directories of the logging
    configuration files (`server.logs.config`, `server.logs.user.config`);
  - the plugins directory (`server.directories.plugins`);
  - the dumps directory (`server.directories.dumps.root`), which holds whole
    database dumps, and the scripts directory
    (`server.directories.script.root`);
  - the metrics directory (`server.directories.metrics`);
  - `certificates` in the installation directory, the `base_directory` of every
    configured SSL policy, enabled or not, and the directory of its
    `private_key`.

  The check runs once, at startup, on the import directory's own path. It
  resolves the symbolic links in that path, so the import directory cannot be
  a link to one of these directories. What the directory contains is checked
  when a file is read; see "File imports stay inside the import directory"
  below. Let only the operator write to the import directory and its parent
  (in Docker, the mounted volume). On a
  case-insensitive file system, create the directories before the server
  starts: two paths that do not exist yet and differ only in case are
  compared as different. Without the setting,
  `LOAD CSV` reads any file the server process can read; a root such as `/`,
  the installation directory or the configuration directory would expose
  configuration, store files and private keys. Set
  `dbms.security.allow_csv_import_from_file_urls=false` if you need no file
  import. The packaged configuration and the Docker image set an `import`
  directory.

  Neo4j 5.26 has no setting that names the configuration directory. A server
  started some other way than the packaged launcher, with `neo4j.conf` outside
  the installation directory and without `NEO4J_CONF`, must keep that
  directory away from the import directory itself.

### File imports stay inside the import directory

In the profile, `LOAD CSV` resolves every symbolic link in a file URL's path
when it reads the file and refuses the read unless the file's real path is
inside the real path of `server.directories.import`. A link inside the import
directory that points outside it is refused whenever it was created, also
after startup; a link that stays inside the directory is followed. Every
file import is refused once the import directory itself resolves to another
place than it did at startup, for example a directory that did not exist
then and was created as a link. The file is then opened by
its real path. Someone who can write to the import directory while a query
runs could still swap a path between the check and the read, so the advice to
let only the operator write there stands. The check covers `LOAD CSV`. A
plugin that reads files itself, such as APOC with
`apoc.import.file.enabled=true`, applies its own rules.

Outside the profile the path is checked by name only, as in Neo4j: a symbolic
link inside the import directory is followed wherever it points.

### Imports cannot reach private addresses

In the profile, `LOAD CSV` and procedures that use Neo4j's URL access checker
(APOC's `apoc.load.*` procedures do) cannot fetch from these addresses:

| Range | What it is |
| --- | --- |
| `0.0.0.0/8`, `::/128` | this host, unspecified address |
| `127.0.0.0/8`, `::1/128` | loopback |
| `169.254.0.0/16`, `fe80::/10` | link-local, which includes the cloud metadata endpoints |
| `10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`, `fc00::/7` | private networks |
| `100.64.0.0/10` | shared address space (carrier-grade NAT, some cloud-internal services) |
| `192.0.0.0/24` | IETF protocol assignments, such as DS-Lite and NAT64 discovery, most of them reachable only inside an operator's network |
| `198.18.0.0/15` | benchmarking, also used for internal test networks and by some local DNS proxies |
| `64:ff9b::/96` | NAT64, which on an IPv6-only network reaches any IPv4 address, private ones included |
| `64:ff9b:1::/48` | local-use NAT64, which likewise reaches IPv4 addresses, private ones included |
| `fec0::/10` | deprecated IPv6 site-local, still routed inside some networks |

These ranges are the profile's default for `internal.dbms.cypher_ip_blocklist`.
That is Neo4j's own setting name, `internal.` prefix included, and DozerDB
adds no other name for it. The setting is empty in Neo4j and outside the
profile. To allow one of the ranges, or to block more, set the setting
yourself: a value in the configuration replaces the default entirely, and an
empty value blocks nothing. For example, to keep the default but allow
`10.20.0.0/16` you list every other range you still want blocked. When the
value you set does not block all of this host and link-local (`0.0.0.0/8`,
`::/128`, `127.0.0.0/8`, `::1/128`, `169.254.0.0/16`, `fe80::/10`), the
server still starts and logs a warning that names the setting and the ranges
left open.

For `LOAD CSV` the profile checks more than the first address of a host:

- a host is refused when any of the addresses it resolves to is blocked;
- every redirect is checked the same way before it is followed (at most ten,
  never to another scheme);
- an `http` or `ftp` fetch connects to the address that was checked, and an
  `https` fetch checks the address again at the moment it connects, so a name
  that resolves to a public address for the check and to a private one for
  the connection (DNS rebinding) is refused before any connection is made;
- each connection is given Neo4j's import timeouts before it is made: 2
  seconds to connect and 10 minutes to read. Neo4j has no setting for them.
  For `http` and `https` Neo4j applies them only after the connection is
  made, so there a host that never answers holds the query for the operating
  system's connect timeout; for `ftp` Neo4j applies them before connecting,
  as the profile does.

A procedure's URL check uses Neo4j's own rule with the same blocklist: the
first address of the host is checked and `http` and `ftp` URLs are pinned to
it. The procedure makes its own connection and follows its own redirects, so
for `https` URLs the address is not checked again when it connects.

With an outbound proxy configured for the JVM, an `http` import asks the
proxy for the address that was checked, and the proxy makes the connection.
With an `https` proxy (`https.proxyHost`) the address checked when the
connection is made is the proxy's own: a proxy on a blocked address makes
every `https` import fail with the blocklist error, and a proxy on a public
address resolves and reaches the destination itself, unchecked.

The blocklist limits only fetches made through Neo4j's import rules and URL
access checker. Plugins that open their own connections, such as those
`NEO4J_PLUGINS` can install with JDBC or Bolt procedures, RDF fetches or
calls to a model provider, are not limited by it; restrict the server's
outbound network access for them. `LOAD ON CIDR` privileges are not
supported.

The profile does not sandbox installed JVM code. A plugin JAR, and especially
one listed as unrestricted, can read files, open network connections and start
its own transactions. Install only reviewed plugins, keep the `plugins`
directory and the configuration writable only by the operator, and see
[client routes, imports and plugins](routes-imports-and-plugins.md) for what
the installed APOC and Open GDS plugins were tested to enforce.

## Differences from Neo4j

- **The hardened profile is a DozerDB setting.** Neo4j 5.26 has no
  `dbms.security.hardened`; it starts with every combination this profile
  refuses (authentication off, plaintext HTTP or Bolt, a trust-all or
  hostname-blind SSL policy, early raw query logging, protocol logging and
  capture, an unconfined import directory, a wildcard unrestricted entry, an
  unmanaged extension). Why: an operator who asks for a secured server should
  get a refusal at startup, not a listener that is quietly weaker than
  intended. With the profile off, the default, each of these settings keeps
  the behaviour the Neo4j Operations Manual 5.26 describes, except as listed
  below and in the pages linked here.
- **Early raw query logging cannot be switched on at runtime in the profile.**
  Neo4j lets `dbms.setConfigValue` change
  `db.logs.query.early_raw_logging_enabled` at any time. Why: its entries carry
  query text with passwords before parsing.
- **The routing listener refuses clients** and **the Unix socket is not an
  unrestricted route**, with or without the profile: see
  [client routes, imports and plugins](routes-imports-and-plugins.md#differences-from-neo4j).
- **Web imports are checked more strictly in the hardened profile.** See
  "Imports cannot reach private addresses". Neo4j's rule, which the default
  profile keeps unchanged, checks every redirect hop against the
  blocklist and connects `http` and `ftp` fetches to the checked address.
  The profile adds:
  - a non-empty default blocklist (loopback, link-local, private and the
    other ranges listed above) unless `internal.dbms.cypher_ip_blocklist` is
    set explicitly, where Neo4j's default is empty; an explicit value that
    leaves this host or link-local open is logged as a warning;
  - every address a host resolves to is checked, where Neo4j checks only the
    first;
  - an `https` connection's address is checked again when it connects, where
    Neo4j checks the name once and lets the connection resolve it again;
  - a redirect to another scheme is refused at that hop, where Neo4j stops
    following and hands back the redirect response unfollowed, which
    `LOAD CSV` then reports as a failure to access the resource;
  - the connect and read timeouts are set before each connection is made,
    where for `http` and `https` Neo4j sets them only after the connection
    is made, so they bound neither the connection nor its first response
    (for `ftp` Neo4j sets them before connecting).

  Why: by default every user holds the LOAD privilege, so any user could make
  the server fetch from an internal service or a cloud metadata endpoint.
  Outside the profile Neo4j's behaviour is unchanged.
- **File imports are confined by real path in the hardened profile.** The
  path is resolved when the file is read; see "File imports stay inside the
  import directory". Neo4j checks the path by name only, so a symbolic link
  inside the import directory is followed wherever it points. Why: a link
  placed in the import directory, for example through a shared Docker volume,
  would let `LOAD CSV` read the configuration, key material or store files.
  Outside the profile Neo4j's behaviour is unchanged.
- **HTTP header values are compared exactly**, with or without the profile.
  Neo4j's HTTP server keeps the header fields it has already read on a
  connection and matches later header lines against them without regard to
  letter case, so on one kept-alive HTTP/1.1 connection an `Authorization`
  header that differs from an earlier one only in case is handled as the
  earlier one: a case variant of an accepted Basic credential or bearer token
  is admitted as the original, and the correct credential sent after a
  refused variant is refused. DozerDB's HTTP and HTTPS connectors compare
  the header values of a request exactly on every connection. Why: base64
  text is case-sensitive, so a case variant is another password or another
  token signature, and every altered credential must be refused wherever it
  arrives; this matters most behind a proxy that shares one connection to
  the server between several clients. No working client is affected: a
  client that sends the same credential again is answered as before. HTTP/2
  connections never had this behaviour.
- **Protocol logging omits contents**, with or without the profile: see
  [Security log](security-audit.md#differences-from-neo4j).

## Outbound identity-provider trust

The server-side provider transport uses JVM PKIX certificate validation and HTTPS
hostname verification, rejects plaintext and redirects, and bounds response size
and elapsed time. The standard JVM `javax.net.ssl.trustStore` settings select JVM
trust; a provider-specific PEM CA bundle can instead be supplied by the provider
integration and replaces, rather than augments, JVM roots for that client.
Trust changes require recreating that client or restarting the server. No
trust-all or hostname-verification-off option is exposed by the transport.

The transport does not itself admit an OIDC provider or validate a token's
issuer, audience, purpose, signature, lifetime or database rights. Those checks
are described in [OIDC authentication](oidc-authentication.md); a successful
TLS handshake alone proves none of those properties.
