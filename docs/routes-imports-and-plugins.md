# Client routes, imports and plugins

With authentication enabled, every enabled client route of the 5.26 line
reaches the same native authentication and the same role policy. A user who
may not write over Bolt may not write over the HTTP API, through a procedure
that runs with the caller's rights or through `LOAD CSV`. Installed plugins
are trusted code: only the APOC and Open GDS procedures listed under
[Installed plugins](#installed-plugins) were tested to keep to the role
policy.

The privileges themselves are described in
[native users, roles and privileges](security-administration.md).

## Client routes

| Route | Behaviour |
| --- | --- |
| Bolt (TCP and WebSocket, `server.bolt.*`) | Authenticated; the role policy applies to every database. |
| Transactional HTTP endpoint (`/db/<database>/tx`) | Authenticated with Basic or, for an [OIDC provider](oidc-authentication.md), a bearer access token; the same role policy applies. |
| Query API (`/db/<database>/query/v2`) | As the transactional endpoint. It reaches the database through an in-process Bolt channel, not a network listener. That channel's diagnostics keep message types only (see [Differences from Neo4j](#differences-from-neo4j)). |
| Discovery (`/`) and Browser assets (`/browser`) | Served without authentication by default (`dbms.security.http_auth_allowlist`); they return no data. |
| Unmanaged HTTP extensions (`server.unmanaged_extension_classes`) | Installed JVM code with its own routes and direct database access; not covered by the role policy. Empty by default; refused by the [hardened profile](secure-connectors.md). |
| Separate routing listener (`dbms.routing.enabled`, on by default as in Neo4j) | With authentication enabled, refuses every client authentication with `Neo.ClientError.Security.Unauthorized`. Driver routing (`neo4j://`) uses the Bolt connector. The hardened profile requires the listener off; see [secure connectors](secure-connectors.md#defaults-that-apply-with-or-without-the-profile) for why the default stays on. |
| Bolt Unix socket (`internal.dbms.loopback_enabled`, an internal setting, off by default) | With authentication enabled it authenticates like the Bolt connector and applies the caller's own role policy to the `system` database and to graph databases. Refused by the hardened profile. |
| Prometheus endpoint and Graphite reporter | Metrics only, no queries; no authentication or TLS, so bind them to loopback. |

With `dbms.security.auth_enabled=false` no route authenticates. The Bolt
connector and the routing listener accept any client without credentials, with
full access to the graph; the Unix socket does too; both HTTP API endpoints
answer a request that carries no credentials. Startup warns about it, and
changes to users, roles and privileges made this way are written to the
security log (see
[administration with authentication disabled](security-administration.md#administration-with-authentication-disabled)).
The hardened profile refuses `dbms.security.auth_enabled=false`.

Procedures run with the caller's rights. A lazily streamed procedure result is
read with the caller's limits on every row, and a procedure that opens its own
transaction through the injected database service still acts as the caller:
without a boosted execute privilege it cannot write when the caller cannot.

## LOAD CSV and URL imports

Reading an external resource needs the `LOAD ON ALL DATA` privilege, which the
PUBLIC role grants by default; `DENY LOAD ON ALL DATA TO <role>` removes it.
The privilege is separate from graph writes: a writer whose LOAD is denied can
still write but cannot read any file or URL, and nothing is opened or fetched;
a reader with LOAD can read a file but cannot write what it read. Procedures
that check URLs through Neo4j's URL access checker, as APOC's `apoc.load.*`
procedures do, are authorized by the same privilege. Address-scoped
`LOAD ON CIDR` privileges are not supported and are refused.

- File URLs resolve inside `server.directories.import`. A path that leaves it
  by name (`../`, an encoded `%2e%2e`, an absolute path) does not read outside
  the directory, and a file URL with a host is refused. By default the path is
  checked by name only, as in Neo4j: a symbolic link inside the import
  directory is followed wherever it points, so let only the operator write to
  the import directory. The hardened profile confines the read by real path
  when the file is read, so a link cannot lead out of the directory
  ([secure connectors](secure-connectors.md#file-imports-stay-inside-the-import-directory)). Without
  that setting, file URLs read any file the server process can read: keep it
  set (the packaged configuration and the Docker image do), or set
  `dbms.security.allow_csv_import_from_file_urls=false`.
- Web URLs (`http`, `https`, `ftp`) follow at most ten redirects, check every
  hop before connecting, and never follow a redirect that changes the scheme,
  so a web URL cannot redirect into the file system. By default no address
  restriction is configured, as in Neo4j: a user with LOAD can make the server
  fetch from any address it can reach, including internal services. Deny LOAD
  to users who do not need it and restrict the server's outbound network
  access, or set `internal.dbms.cypher_ip_blocklist`. The hardened profile
  blocks loopback, link-local and private addresses unless that setting is
  set explicitly, and checks every address a `LOAD CSV` fetch connects to
  ([secure connectors](secure-connectors.md#imports-cannot-reach-private-addresses)).
- The URL access checker given to procedures checks the LOAD privilege and,
  for web URLs, the redirect and address rules. It does not confine a file
  path; the procedure itself must (APOC reads files only when
  `apoc.import.file.enabled=true`, inside the import directory by default).

## Installed plugins

A plugin listed in `dbms.security.procedures.unrestricted` is trusted JVM code.
It can receive internal components, read files, open network connections and
start transactions; the role policy cannot contain what such code does by
itself.

These procedures were tested with a user who may read only some nodes and may
not write:

- APOC: `apoc.create.node`, `apoc.merge.node` and `apoc.cypher.doIt` refuse
  the write; `apoc.cypher.run` returns only the nodes the user may read;
  `apoc.periodic.iterate` runs each batch as the user, so every batch fails
  and nothing is written; `apoc.load.json` is authorized by the LOAD
  privilege.
- Open GDS: `gds.graph.project` projects only the nodes the user may read;
  `gds.pageRank.write` refuses the write-back; the graph catalog is per user,
  and a user can neither see nor drop another user's graph.

`apoc.periodic.submit` accepts the user's background job, and no write was
observed, but the job's identity is not checked directly. Other APOC and GDS
procedures (exports, triggers, other write modes, extended APOC) were not
tested. DozerDB's authentication event health component is given only to
unrestricted plugins; a plugin that is not listed is refused when it asks for
it. The Docker image's `NEO4J_PLUGINS` lists `apoc.*` and `gds.*` as
unrestricted.

### Code that runs inside the server

The rules above are for a signed-in user's calls. Code that opens a
transaction of its own inside the server has no user: an APOC trigger in the
`after` or `afterAsync` phase, a plugin's background job started by the
server, an unmanaged extension, an embedded application calling `beginTx()`.
As in Neo4j, such a transaction has full access, and the procedures it calls
are not checked against anyone's privileges. This holds in the default and in
the hardened profile, and nothing such code does is refused for lack of a
user. A user who may install a trigger can therefore have statements run with
full access when other users write; grant that right as you would grant
administration.

Which code may be loaded and what it may reach is set with Neo4j's own
settings, and the hardened profile relies on them:

- `dbms.security.procedures.allowlist`: the only procedures and functions
  loaded from plugins. Unset, everything in the plugins directory loads.
- `dbms.security.procedures.unrestricted`: the procedures and functions
  allowed to use internal APIs, outside the sandbox. Keep the list as short
  as the plugins need.

## Differences from Neo4j

- **Web imports cannot reach private addresses in the hardened profile.**
  Loopback, link-local and private addresses are blocked unless
  `internal.dbms.cypher_ip_blocklist` is set explicitly, and `LOAD CSV`
  checks every address it connects to. Neo4j's blocklist is empty
  unless set. Why: every user holds LOAD by default, so any user could reach
  internal services through the server. By default DozerDB behaves as Neo4j
  does.
- **File imports are confined by real path in the hardened profile.** The
  path is resolved when the file is read and must stay inside the import
  directory. Neo4j checks the path by name only and follows a symbolic
  link inside the import directory wherever it points. Why: such a link would
  expose files outside the directory. By default DozerDB behaves as Neo4j
  does. Both rules are described in
  [secure connectors](secure-connectors.md#plugins-and-file-import).
- **The routing listener refuses clients.** Neo4j uses the separate routing
  listener between the members of an Enterprise cluster. A standalone DozerDB
  has no such peer, so with authentication enabled every login on it is
  refused. Why: a listener that is open by default must not be a second,
  unexamined way in.
- **The Unix socket is not an unrestricted route.** Neo4j describes the
  loopback connector as one whose authenticated users run without security
  restrictions. DozerDB authenticates it with the same accounts and applies
  the caller's own roles. Why: local access to a socket file should not grant
  more than the account holds.
- **Role administration needs a policy.** With
  `dbms.security.auth_enabled=false`, on an installation that has never run
  with authentication enabled, role administration such as `CREATE ROLE`
  fails with `Neo.ClientError.Statement.ArgumentError` and a message that
  names `dbms.security.auth_enabled`, on the Bolt connector, the routing
  listener and the Unix socket. Neo4j Enterprise performs role administration
  with authentication disabled on any installation. Why: DozerDB creates its
  role policy when authentication is first enabled; before that there is no
  policy to administer. On an installation that has a policy the commands
  work with authentication disabled and are written to the security log;
  see [native users, roles and privileges](security-administration.md#differences-from-neo4j).
- **The Query API's internal Bolt client logs message types only.** The
  Query API's in-process Bolt client logs each statement it forwards and each
  reply at DEBUG. DozerDB logs the message type only
  (`C: RunWithMetadataMessage[contents omitted]`,
  `S: RECORD [contents omitted]`, `S: FAILURE [contents omitted; code: ...]`);
  Neo4j logs the statement, its parameters, every record and the failure
  message. After a fatal error on that channel, Neo4j also writes a
  hexadecimal dump of each reply the client ignores at WARN, and the client's
  decoding and encoding failures quote the reply or the request; DozerDB
  writes `Message: [contents omitted]` in place of the dump and logs such a
  failure by the class names of its exception chain. A failure counts as the
  client's when an exception message in the chain contains
  `inbound message:` or `outbound message:`, or when a Netty
  `CodecException` in it is written by a logger under
  `org.neo4j.bolt.connection.` or has a stack frame, its own or a cause's, of
  a class under `org.neo4j.bolt.connection.` or
  `org.neo4j.server.queryapi.driver.`; the Bolt server's own codec failures
  keep their messages and stack traces, unless an exception message in their chain
  contains one of those two phrases. Why: with the server's
  loggers at DEBUG, statements carrying password literals and result values
  would be copied into `debug.log`, and the WARN reaches it at the default
  level. The responses the Query API returns are unchanged. See "Diagnostic
  credential protection" in [Security audit](security-audit.md).
