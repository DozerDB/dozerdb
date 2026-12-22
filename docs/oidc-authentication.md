# OIDC access-token authentication

Explicitly configured OIDC access tokens authenticate over Bolt and the HTTP
API and use the same database role policy as native users.
Successful identity-provider login alone does not grant database rights.
To see it working first, start the demo in
[Try single sign-on with Keycloak](sso-quickstart.md).

Configure a provider and a database resource audience distinct from OAuth
client IDs. For a Keycloak provider issuing RFC 9068 RS256 access tokens:

```properties
dbms.security.authentication_providers=native,oidc-corporate
dbms.security.authorization_providers=native,oidc-corporate
dbms.security.oidc.corporate.issuer=https://identity.example/realms/database
dbms.security.oidc.corporate.audience=dozerdb
dbms.security.oidc.corporate.jwks_uri=https://identity.example/realms/database/protocol/openid-connect/certs
dbms.security.oidc.corporate.claims.username=preferred_username
dbms.security.oidc.corporate.claims.groups=groups
dbms.security.oidc.corporate.authorization.group_to_role_mapping=/database-readers=reader;/database-writers=editor
dbms.security.oidc.corporate.config=token_type_authentication=access_token;token_type_principal=id_token
```

Provider chains must be nonempty and contain unique entries. Native authentication
requires `native` in the authorization chain. An OIDC provider in the
authentication chain must also be in the authorization chain, unless
`dbms.security.require_local_user=true` and `native` is in the authorization
chain (roles then come from linked local users only). An OIDC provider in the
authorization chain must also be in the authentication chain. Unsupported
combinations refuse startup with the setting name and repair guidance.

The database audience is set only by `audience`; the spelling
`claims.audience` refuses startup and names `audience`. The standalone
`client_id` setting has no effect, as the Neo4j Operations Manual 2026.11
documents it on the page "Configuration settings": no authorized-party check
derives from it and a warning is logged when it is set. A Browser's client ID
belongs in the `client_id` entry of the `params` map.

These settings require restart. `ca_bundle` may name a PEM CA bundle for this
provider; otherwise the JVM trust roots apply. HTTPS certificate chains and
hostnames are always verified. The issuer must match exactly. Configure either
`jwks_uri` or `well_known_discovery_uri`; explicit JWKS configuration takes
precedence. Discovery must identify the configured issuer, and its JWKS must
share its origin unless the operator explicitly configures the JWKS endpoint.
Redirects and token-supplied key endpoints are refused.

The initial provider profile requires signed `at+jwt` access tokens, RS256 and
an RSA public key of 2048–8192 bits. A supplied signed payload `typ` must be
`Bearer`. Required claims are `iss`, `aud`, `sub`, integer `iat` and integer
`exp`, the configured username claim and, when the provider is in the
authorization chain, the groups claim: one group string or an array of group
strings. Optional
`nbf` must be an integer. Expired credentials fail without an expiry grace
period; future `iat`/`nbf` has at most 30 seconds of clock skew. Maximum issued
lifetime is one hour. Keep clocks synchronized. Malformed, duplicate,
oversized, opaque, wrong-purpose or unsupported-algorithm credentials fail.

ID-token database credential mode is unsupported. An existing integration
using `token_type_authentication=id_token` must obtain an access token intended
for the database and change that setting to `access_token`. A valid ID token
cannot substitute for a database access token. Browser session/display use of
an independently validated ID token remains separate; the example preserves
`token_type_principal=id_token` for that purpose.

An explicit group map disables same-name role fallback. Its values name real
database roles; it does not create roles. An absent map associates verified
group names only with existing role names. Unknown groups grant no mapped
role. The common PUBLIC policy still applies. Realm/client role arrays are
not automatically database roles.

Use a driver bearer credential. With one configured OIDC provider, an
unqualified bearer selects it. With several, select the exact client-facing
realm `oidc-<name>`. Basic credentials carrying the access token as the
password are accepted with the realm `oidc-<name>`, and without a realm only on
a server whose authentication chain is exactly one OIDC provider. Beside
`native`, realm-less Basic credentials are always native passwords: a token
sent that way fails as a wrong password and is never tried as a token. The
Basic principal is ignored; the identity comes from the verified token. Only
configured providers are eligible. An invalid or unavailable external provider
never falls back to a native account. When the provider's keys cannot be
obtained or trusted (the provider is unreachable, TLS verification fails, the
key endpoint redirects, or discovery names another issuer or key origin),
authentication fails with `Neo.TransientError.Security.AuthProviderFailed`,
also while a repeated attempt is rate limited; an invalid credential fails as
unauthorized. The access-token migration guidance is given only for a token
whose signature verifies against the configured provider's keys; any other
token receives the plain unauthorized refusal. A credential larger than the
Bolt connector accepts in an unauthenticated message (8 KiB for the whole
message by default) is refused by the connector as
`Neo.ClientError.Request.Invalid` before any provider sees it; keep access
tokens well below that size. Native Basic credentials remain a separate path
when `native` is configured: they use an empty realm or the realm `native`, and
native records and reports its own failures. Basic credentials naming an
unconfigured realm are refused, also on a server with no OIDC provider. Trying
several providers in turn for one credential is not supported: a credential
reaches exactly one provider.

The HTTP API accepts the same access tokens: send
`Authorization: Bearer <access token>` to the transactional endpoint
(`/db/<database>/tx`) or the Query API (`/db/<database>/query/v2`). The token
is validated exactly as over Bolt and the same role policy applies: a token for
another audience, an expired token or an invalid one is refused with HTTP 401
and `Neo.ClientError.Security.Unauthorized`; an operation the mapped roles do
not permit fails with `Neo.ClientError.Security.Forbidden` and changes nothing.
A token issued without the scope that carries the database audience lacks that
audience and is refused; DozerDB checks the audience, not the `scope` claim, so
bind the database audience to the scope in the identity provider. Responses
never echo the token. Prefer HTTPS: a bearer token sent over plain HTTP can be
read and replayed until it expires.

Every request's token is validated as it was sent. A token that differs from an
accepted one in a single character, including a change of letter case only, is
another token and is refused with HTTP 401, on the connection that carried the
accepted token as on a new one; the same holds for Basic credentials. See
"Differences from Neo4j" below.

## Token shapes accepted and refused

Identity providers issue tokens in other shapes than this profile. Only the
first row is accepted; check what your provider issues before you connect
clients. A Bolt client is refused with `Neo.ClientError.Security.Unauthorized`
and the message shown:

| Token | Result and message |
| --- | --- |
| Access token with header `typ` `at+jwt`, signed RS256 by a key of the configured provider, `exp - iat` at most 3600 seconds, and the claims above | Accepted |
| Signed by the configured provider, with header `typ` `JWT` (the type many providers give their access tokens), no `typ`, or any other text (`application/at+jwt` and `AT+JWT` included; a `typ` that is blank, not a string, longer than 256 characters or holds a control character gets the general refusal below) | Refused: `Unsupported authentication token: OIDC database credentials require access_token with signed at+jwt purpose and database-resource audience; ID-token credential mode is unsupported. Obtain a database access token; separate Browser ID-token display/session use remains allowed.` |
| An ID token signed by the configured provider (header `typ` other than `at+jwt`, or a payload `typ` other than `Bearer`) | Refused, with the same message |
| Signed by the configured provider for this database, with `exp - iat` above 3600 seconds | Refused: `Unsupported authentication token: OIDC database credentials may be valid for at most one hour: exp - iat must not exceed 3600 seconds. Configure an access-token lifetime of one hour or less at the provider.` |
| Signed with any other algorithm: RS384, RS512, PS256 or another RSASSA-PSS algorithm, ES256 or another elliptic-curve algorithm, HS256 or another HMAC algorithm, or `none` | Refused: `The client is unauthorized due to authentication failure.` |
| Not signed by a key the configured provider publishes, or failing any other check | Refused: `The client is unauthorized due to authentication failure.` (`TokenExpired` for an otherwise valid token past its expiry, see "Token expiry and renewal") |

A token is told what to change only when its signature verified against the
configured provider's keys: an unverified header never selects the answer, so
a token signed with another algorithm gets the general refusal. Every refusal
writes one line to the security log at ERROR, `action=AUTHENTICATION_FAILURE`
with `reason=INVALID_TOKEN` (`UNKNOWN_KEY` for a key ID the provider does not
publish, `TOKEN_EXPIRED` for a token past its expiry) and the provider's name;
the line never carries the token, and the refusal writes no other security
event. A user who logged in through OIDC cannot change a password with
`ALTER CURRENT USER SET PASSWORD`; that refusal is written as
`AUTHORIZATION_DENIED` with reason `NOT_NATIVELY_AUTHENTICATED` (see
[What is logged](security-audit.md#what-is-logged)). Configure
the provider to issue RFC 9068 access tokens (`typ` `at+jwt`) signed RS256 for
the database's audience, with a lifetime of one hour or less.

## UserInfo

`get_username_from_user_info=true` and `get_groups_from_user_info=true` read
the username claim or the groups claim (or both) from the provider's UserInfo
endpoint instead of the token. `user_info_uri` names the endpoint; otherwise
the discovery document's `userinfo_endpoint` is used, which must share the
discovery origin. UserInfo is called only after the token is verified, over
the same verified HTTPS transport and bounds as the key endpoint, with that
token as bearer credential. Its `sub` must equal the token's `sub`; issuer,
audience and lifetime always come from the token. A 401 or 403 answer, a
different subject or an invalid selected claim fails as unauthorized; an
unreachable endpoint, another status, a non-JSON answer (signed UserInfo
responses are not supported), duplicate fields or an oversized answer fails as
`Neo.TransientError.Security.AuthProviderFailed`. A discovery document that
cannot name a usable endpoint (unreachable, another issuer, a missing or
oversized `userinfo_endpoint`, or another origin) fails the same way; after
such a failure, logins that need UserInfo fail without contacting discovery
again for ten seconds, the same bound as a key refresh. UserInfo responses are
not cached.

## Linking external identities to local users

`dbms.security.require_local_user=true` (default `false`) requires a local user
linked to the external identity:

```cypher
CREATE USER jake SET AUTH 'oidc-corporate' {SET ID 'jake-at-idp'} SET HOME DATABASE sales
GRANT ROLE editor TO jake
```

The ID must equal the value of the provider's configured username claim.
A login succeeds only when exactly one local user carries that provider and ID
and is not suspended; the session then runs as that user (`SHOW CURRENT USER`
shows `jake`) with its home database. Roles are the union of the linked user's
native roles, when `native` is in the authorization chain, and the provider's
mapped groups, when the provider is in the authorization chain. A link is
specific to its provider: the same ID linked under another provider, or a user
whose name equals the ID, is never used. A user created only with external
links has no password and cannot log in natively.

Link, status and role changes apply to the next transaction of an existing
connection: suspension or removing the link refuses it, a committed change
retires transactions admitted earlier, and after `RENAME USER` the connection
must authenticate again (a new user given the old name gains nothing from the
link). `ALTER USER ... SET AUTH` and `REMOVE AUTH` change links;
`SHOW USERS WITH AUTH` lists them. Link changes are written to the security log
as policy changes.

With `require_local_user=false`, links can be created ahead of a migration but
have no effect: external identities act with their mapped groups only, under
the provider-qualified name described below, and never receive a local user's
roles, home database or self-service rights. Creating a link then returns the
`ExternalAuthNotEnabled` notification, and a link to a provider that is not in
the authentication chain returns `AuthProviderNotDefined`. User tags remain
unsupported.

## Names of external identities

An external identity that is not linked to a local user acts under the name
`oidc-<provider>:<username>`, for example `oidc-corporate:jake` for the
username claim `jake` from the provider `corporate`. `SHOW CURRENT USER`,
`SHOW TRANSACTIONS`, `dbms.listConnections` and the security log show that
name. The query log names a query's executing user, so
it shows that name as well. Its own transactions and connections are those
listed under it: it can view and terminate them, as any user can its own.
`SHOW USER PRIVILEGES` without a name lists, under that name, the privileges
of the roles the identity acts with (its provider's mapped roles and `PUBLIC`).
A local user cannot be named this way (local user names cannot contain `:`,
and provider names may contain only letters, digits, `_` and `-`), so the name
never refers to a local user or to another provider's identity:

- an external identity whose username equals a local user's name (`neo4j`, for
  example) cannot view or terminate that user's transactions or connections,
  read that user's privileges with `SHOW USER neo4j PRIVILEGES` without the
  privileges that command requires for other users, does not see that user's
  details in `SHOW CURRENT USER`, and does not start in that user's home
  database;
- the local user cannot view or terminate the external identity's
  transactions or connections by name;
- equal usernames from two providers are two names (`oidc-a:carol`,
  `oidc-b:carol`).

Privileges that name a user, such as `TERMINATE TRANSACTION (jake)`, match
that name, so they do not cover the external identity `oidc-corporate:jake`.

Two subjects of the same provider that present the same username claim share
the name. Their roles and audit records stay their own (each keeps its issuer
and subject), but each can view and terminate the other's transactions and
connections, as its own. Configure a username claim the provider keeps unique:
the default `sub`, or a `preferred_username` the provider does not let two
accounts share.

A linked identity (`require_local_user=true`) acts under its local user's
name, because it is that user.

The name is the provider's value, character for character. A username claim
with a C1 control, a line or paragraph separator or a bidirectional control
is admitted and shown escaped in the logs, and refused in the hardened
profile; see "Differences from Neo4j" below.

## Differences from Neo4j

- Unlinked external identities act under `oidc-<provider>:<username>`. The Neo4j
  Operations Manual 2026.11 ("Single sign-on integration") uses the username
  claim itself as the database username. Users may always view and terminate
  their own transactions ("Show and terminate transactions") and connections
  ("Manage connections"), and `SHOW USER <name> PRIVILEGES` needs no privilege
  for oneself; all of these are decided by comparing that name. A username
  claim equal to a local user's name, or to another provider's username, would
  then let one identity read and stop another's work and read its privileges.
  DozerDB keeps external identities apart by name so that no username claim can
  act as someone else. Linked identities keep the local user's name. Within
  one provider the name still follows the username claim, as in Neo4j, so two
  subjects presenting the same claim share it (see "Names of external
  identities").
- Only an access token issued for the database authenticates. The Neo4j
  Operations Manual 2026.11 ("Configuration settings", the provider `config`
  setting) also lets `token_type_authentication` be `id_token`. DozerDB
  refuses to start with that value, with guidance to obtain an access token and set `access_token`, and
  refuses an ID token sent as a credential even when it carries the database's
  audience. `token_type_principal=id_token` keeps working for the name Browser
  displays. Why: an ID token tells a client application who signed in; it is
  not issued to authorize requests to the database, and a valid signature
  alone does not show what a token was issued for.
- One token profile is accepted: a signed access token of type `at+jwt`,
  RS256, verified with an RSA public key of 2048 to 8192 bits; a payload `typ`
  claim, when present, must be `Bearer`. A token of another type or algorithm
  is refused as `Unauthorized`, where Neo4j accepts further token types and
  signing algorithms. Why: a declared access-token type keeps the provider's
  other tokens from being replayed at the database, and one algorithm leaves
  no room for a token that chooses a weaker one.
- A token's lifetime is bounded and expiry has no grace. `exp - iat` may be at
  most one hour, `iat` and `nbf` at most 30 seconds in the future, and a token
  is refused from the second it expires. These bounds are DozerDB's own; the
  Neo4j Operations Manual 2026.11 ("Single sign-on integration") names none.
  Why: a token cannot be withdrawn before it
  expires (see "Lifecycle"), so its lifetime is how long a disabled account or
  a removed group still has access.
- A user name, subject or group from a token may hold a C1 control or DEL
  (U+007F to U+009F), a line or paragraph separator (U+2028, U+2029) or a
  bidirectional control (U+061C, U+200E, U+200F, U+202A to U+202E, U+2066 to
  U+2069). DozerDB admits such a token, as Neo4j does, and the name is the
  provider's value wherever it is data (`SHOW CURRENT USER`, role mapping,
  linking). Where an operator reads it (`security.log`, `query.log`,
  `neo4j.log`, `debug.log`, in plain text and JSON) each such character is
  written as `\uXXXX`; Neo4j writes the name unchanged. With
  `dbms.security.hardened=true` the token is refused as `Unauthorized`
  instead. Why: names in right-to-left scripts can carry direction marks, so
  refusing them by default could stop a setup that works on Neo4j; unescaped,
  such a character could split a log line or change the order in which a
  terminal displays it, and the hardened profile does not admit the name at
  all. The zero-width joiners are accepted and written as they are in both
  profiles. A token with a C0 control (U+0000 to U+001F) in one of these
  claims is refused in both.
- Over HTTP and HTTPS, a bearer token or Basic credential that differs only in
  letter case from one accepted earlier on the same connection is refused.
  Neo4j's HTTP server matches a header line against the header fields it has
  already read on a kept-alive HTTP/1.1 connection without regard to letter
  case, so such a variant is handled as the earlier credential and never
  reaches validation (and the correct credential sent after a refused variant
  is refused). DozerDB compares header values exactly on every connection.
  Why: a case variant of a token carries another signature, and a token whose
  signature does not verify must be refused wherever it arrives. See
  [secure connectors](secure-connectors.md#differences-from-neo4j).
- Database credentials are access tokens of one profile only: header `typ`
  `at+jwt`, RS256, and a lifetime of at most one hour (see "Token shapes
  accepted and refused"). Neo4j's OIDC integration also takes ID tokens as
  database credentials (`token_type_authentication=id_token`, Neo4j Operations
  Manual 2026.11, "Configuration settings"); DozerDB refuses them, and
  refuses access tokens typed `JWT` or untyped, tokens signed with other
  algorithms and tokens valid for longer than one hour. Why: an ID token is
  issued to the client application, not to the database, and the token type is
  what tells a signed access token apart from it; a short lifetime bounds how
  long a token stays usable after the provider disables its user, since a
  signed token cannot be recalled (see "Revocation at the identity provider").
  Change: configure the provider to issue `at+jwt` access tokens for the
  database's audience, signed RS256, valid for one hour or less.

## Lifecycle

External identity retains provider, issuer and subject independently of its
name. A username claim equal to a native user's name acquires neither that
account's roles nor its self-service rights (see "Names of external
identities").
Derived transaction admission retains the qualified identity and captured role
policy, applies that policy to the target database, and preserves procedure
restrictions. A stale captured policy or expired credential refuses new derived
admission. A derived transaction cannot run longer than what is left of the
first transaction's timeout, as for a native user; when the token expires
before that, it is ended then, as token-expired.

Transactions of external principals are admitted through the same
authorization lease as native ones. A committed policy change that concerns
an external principal ends its open transactions: their next operation or
commit fails with `Neo.ClientError.Security.AuthorizationExpired` and the
transaction changes nothing. A change concerns an external principal when it
changes a role its groups map to (privileges, name, removal, or a role
created under a mapped name), its linked local user, `PUBLIC`, or any auth
provider link; changes to other users and roles leave its open work running.
See [Which open work a policy change ends](security-administration.md#which-open-work-a-policy-change-ends).

Security log entries for privileged actions by an external principal carry
the selected provider and the provider-qualified principal identifier.

Authentication and denial events omit credentials and retain provider-qualified
principal identifiers. External success and denial evidence includes captured
effective role names, bounded to 128 names with a total count and completeness
flag. Uncaptured roles are marked unknown. Policy changes are logged as
[committed policy changes](security-audit.md#committed-policy-changes).

### Token expiry and renewal

A transaction never outlives the access token it was admitted with, and a
renewed token never extends a transaction admitted with an earlier one. Once
the token's `exp` has passed:

- A login with the token fails with `Neo.ClientError.Security.TokenExpired`.
  Only a token that verifies in every other respect (signed by a key of the
  configured provider, access-token type, issuer, audience, `iat` and `nbf`,
  subject) is told that it expired; any other token fails as
  `Neo.ClientError.Security.Unauthorized`. Over HTTP an expired token is
  answered with 401, as any invalid credential.
- A connection authenticated with the token is refused new transactions with
  `TokenExpired`.
- Operations, commit and the release of further result records of a
  transaction admitted with the token are refused with `TokenExpired`, and the
  transaction changes nothing.
- The server ends an open transaction, and a statement still running in it,
  with `TokenExpired`, through its transaction monitor. The monitor runs every
  `db.transaction.monitor.check.interval` (default two seconds), so running
  work ends within that interval after the expiry, plus the time the statement
  takes to reach its next termination check. A transaction timeout earlier
  than the expiry still applies with its own status. A transaction whose
  commit was already permitted before the expiry completes. The monitor does
  not end a schema transaction (one that creates or drops an index or
  constraint); its next operation and its commit are refused instead.

The connection itself stays open, so a driver can re-authenticate on it.
Drivers renew on `TokenExpired`: a driver created with a bearer token manager
(`AuthTokenManagers.bearer` in the Java driver, `authTokenManagers.bearer` in
the JavaScript driver) asks its token provider once for a new token and retries
work run as a managed transaction (`executeRead`, `executeWrite`,
`executeQuery`). New transactions then run as the identity the new token names.
Give the token manager the token's expiry as well, so that it renews ahead of
time: the JavaScript driver 6.3.0 renews on `TokenExpired` only for a
connection it already holds, and a login refused as expired on a new
connection does not reach its token manager.
An explicit transaction that outlived its token is not retried by the driver
and never replayed by the server: begin a new one. An authorization denial
(`Neo.ClientError.Security.Forbidden`) or an invalid credential
(`Unauthorized`) is not expiry and does not cause a renewal. A driver created
with a fixed bearer token cannot renew; create one with a new token.

### Signing keys

The provider's keys are trusted under these bounds:

| Bound | Value |
| --- | --- |
| Algorithm and keys | RS256 only, with RSA public keys of 2048 to 8192 bits. Every key needs a `kid`, unique in the key set; `use` must be `sig` or absent, `alg` `RS256` or absent and `key_ops` exactly `verify` or absent. Other keys in the set are ignored. |
| Key set response | At most 64 keys and 256 KiB, complete within five seconds, over verified HTTPS, no redirects. |
| Freshness | A key set fetched successfully is used for five minutes without a new fetch. |
| Fetches | When a token names a key ID that is not in the set, when a token's signature does not verify with the key the set holds under its key ID, when the set is older than five minutes, or when a connection starts a transaction and the set is older than five minutes. At most one fetch per provider at a time and one every ten seconds, whatever the number of logins or key IDs. A login that needs the fetch makes it. While another caller's fetch is in progress, a login whose key set is no longer fresh (or that has none yet) waits for that fetch (at most ten seconds, the time a fetch may take) and decides with its result; a login whose key set is still fresh does not wait, so a token with a key ID or key material that set lacks fails at once as `Unauthorized`, even when the fetch in progress would bring its key. A transaction start only triggers a fetch in the background. Nothing else waits for a fetch. |
| Token lifetime | `exp - iat` at most 3600 seconds; `iat` and `nbf` at most 30 seconds in the future; no grace after `exp`. |

Rollover: publish the new key in the provider's key set, then sign with it. A
token signed with a key DozerDB has not seen yet causes one fetch; for up to
ten seconds after the previous fetch, such tokens fail as `Unauthorized` until
that fetch is allowed, and while that fetch is in progress other tokens with
keys DozerDB has not seen fail as `Unauthorized` too, without waiting for it.
Tokens signed with the old key keep working while the old key stays published.
A provider that replaces the key material under an existing key ID is handled
the same way: the first token signed with the new material causes one fetch,
and the old material is then withdrawn as below.

Withdrawing a removed or compromised key: delete it from the provider's key
set, or replace its material under the same key ID. Trust is bound to the key
material, identified by its RFC 7638 thumbprint, not to the key ID alone.
DozerDB learns of the withdrawal at its next successful fetch: the first login
or new transaction once its key set is older than five minutes (a new
transaction starts that fetch in the background and does not wait for it), or
sooner, a login with a key ID or key material it has not seen. From then on
the key material does not authenticate: logins with tokens it signed fail as
`Unauthorized`; connections authenticated with such tokens are
refused new transactions, and transactions admitted with them are refused
further operations and commit, both as `Unauthorized` and with no effect. A
statement that makes no further operation or check runs at most until its
token expires. For immediate effect, restart DozerDB: the key set is held in
memory only.

When a fetch fails (the provider is unreachable, TLS verification fails, the
endpoint redirects, or the document is malformed or names another issuer or
origin), DozerDB keeps the key set it has until its five minutes end, and then
refuses logins with `Neo.TransientError.Security.AuthProviderFailed` until a
fetch succeeds, trying at most once every ten seconds. A login that arrives
while another caller's fetch is in progress, after the five minutes or before
the first fetch since startup, waits for that fetch and is refused this way
only if the fetch fails or does not end within its ten seconds: a slow but
working provider is not reported as unavailable. During a provider outage such
a login therefore holds its connection for up to ten seconds before it is
refused. A failed fetch never extends trust beyond those five minutes and never
withdraws a key: connections and transactions admitted before the outage keep
their key and end, at the latest, when their token expires. Changing the issuer
or key endpoint requires a restart, which starts with no key set.

### Revocation at the identity provider

An access token is a signed JWT that DozerDB verifies offline. Neither DozerDB
nor the identity provider can recall one that was issued: DozerDB does not
promise immediate revocation. What each identity provider action changes:

| Action at the identity provider | New tokens | The token already issued, its connections and its open transactions |
| --- | --- | --- |
| Remove the user from a group | Issued without the group (a refresh succeeds), so its mapped roles are gone | Keep the group, and its roles, until the token expires |
| Disable the account | Not issued from a refresh token | Accepted until the token expires |
| End the user's sessions (log out) | Not issued from those sessions: refresh fails | Accepted until the token expires |

The bound is therefore the remaining lifetime of the access tokens the provider
issues: at most one hour under this profile. Configure a shorter access-token
lifetime at the provider (minutes) for a tighter bound; drivers renew as above.
At expiry, running work ends as described under "Token expiry and renewal". To
remove an identity's database authority at once, change database policy
instead: a committed policy change (revoking a role from a linked local user,
suspending it, or revoking privileges from the mapped role) ends that
identity's open transactions and applies to the next transaction of every
connection.

### Security events

Provider events record the lifecycle with these reasons, never with a token,
key, endpoint or provider response:

- `AUTHENTICATION_FAILURE` with `TOKEN_EXPIRED` for an expired token at login,
  `UNKNOWN_KEY` for a token naming a key ID the provider does not publish, and
  `INVALID_TOKEN` for other invalid tokens.
- `AUTHORIZATION_DENIED` with `TOKEN_EXPIRED` when a connection's token expired,
  and `KEY_WITHDRAWN` when the provider withdrew the key that signed it.
- `TRUST_FAILURE` with `PROVIDER_UNAVAILABLE` when the provider's keys cannot
  be fetched or trusted.

### Differences from Neo4j in the token lifecycle

- OIDC logins and privileges are not cached. The Neo4j Operations Manual
  2026.11 ("Configuration settings") documents `dbms.security.auth_cache_ttl`
  (default ten minutes), `dbms.security.auth_cache_use_ttl` and
  `dbms.security.auth_cache_max_capacity` for the information of external
  providers, OIDC included; with `auth_cache_use_ttl=false` that cache never
  expires. DozerDB keeps no such cache: every login verifies the token, and
  every transaction resolves the identity's roles from the current policy and
  checks the token's expiry and signing key. The native authorization cache
  does not apply to external identities, even those linked to local users.
  DozerDB recognises these settings only to refuse them. With strict
  configuration validation
  (`server.config.strict_validation.enabled=true`, the default) a
  configuration that sets any of them does not start: startup fails with an
  error that names the setting and says that DozerDB has no authentication
  cache. With strict validation turned off, DozerDB logs that as a warning,
  ignores the setting and starts. Remove them from a configuration migrated
  from Neo4j.
- The manual's page "Single sign-on integration" does not describe token
  expiry, key rotation or running transactions; the behaviour above is
  DozerDB's own contract.

## Browser single sign-on

The Browser packaged with DozerDB signs in through the identity provider with
OAuth 2.0 Authorization Code and S256 PKCE as a public client, then connects
with the access token as a bearer credential for its provider. The database,
not Browser, decides what the signed-in user may do: the server enforces the
same role policy for Browser as for any driver. Add the Browser client to the
provider's settings:

```properties
dbms.security.oidc.corporate.display_name=Corporate SSO
dbms.security.oidc.corporate.auth_flow=pkce
dbms.security.oidc.corporate.well_known_discovery_uri=https://identity.example/realms/database/.well-known/openid-configuration
dbms.security.oidc.corporate.params=client_id=dozerdb-browser;response_type=code;scope=openid profile
dbms.security.oidc.corporate.config=token_type_authentication=access_token;token_type_principal=id_token;principal=preferred_username
```

The server's discovery response (HTTP `/` and the Bolt port) lists each
configured provider that has a `client_id` in `params`, in the order of
`dbms.security.authentication_providers`, as `oidc-<name>` with its display
name, issuer, endpoints, client parameters and client configuration. JWKS,
audience, CA bundle and group mapping are not sent. A provider without
`params` (for example one used by service clients only) is not offered in
Browser. `auth_endpoint` and `token_endpoint` may be set explicitly (HTTPS,
or plain HTTP to `localhost`, any `127.0.0.0/8` address or `[::1]` for a development identity
provider); otherwise Browser reads them from `well_known_discovery_uri`, whose `issuer`
must equal the configured issuer. That discovery document and the token
endpoint must allow cross-origin requests from the Browser origin (in
Keycloak, the client's web origin).

Configure the identity provider client as a public client with the
Authorization Code flow, S256 PKCE required, no client secret, implicit flow
and password grant disabled, the Browser origin as its only web origin, and
exactly one redirect URI: the Browser page URL followed by
`?idp_id=oidc-<name>&auth_flow_step=redirect_uri`, for example
`https://db.example:7473/browser/?idp_id=oidc-corporate&auth_flow_step=redirect_uri`.
This is the redirect URI earlier Browser releases used, so an existing
registration keeps working. Browser asks for the authorization response in the
URL fragment, so the authorization code does not reach the database's HTTP
server. An identity provider that ignores that request and returns the code in
the query is still accepted: Browser removes the response from the address bar
and the tab's history entry at once and checks it like any other, but the code
has then reached the server that serves Browser. When HTTP request logging is on
(`dbms.logs.http.enabled=true`, off by default), the server's `http.log`
records that request URL with the code. Browser's page sets the
`no-referrer` referrer policy, so the code is not repeated in the Referer of
later requests. The code is useless without the PKCE verifier, which never
leaves Browser, but prefer an identity provider that honours
`response_mode=fragment`. The access token must carry the database
audience (`dbms.security.oidc.<name>.audience`) and meet the token profile
above; an access token for the Browser client's own audience only is refused.

Refused settings, each at startup with the setting name and the required
change:

- `auth_flow=implicit`. Implicit flow is unsupported; reconfigure the identity
  provider client for Authorization Code with S256 PKCE and set
  `auth_flow=pkce` or remove the setting.
- `code_challenge_method` other than `S256` in `config`, `params` or
  `auth_params`.
- `client_secret`, `client_assertion` or `client_assertion_type` in `params`,
  `auth_params` or `token_params`. Browser receives every one of these values
  through discovery and must never hold a secret.
- A `response_type` other than `code` in `params` or `auth_params`.
- `auth_endpoint` or `token_endpoint` with plain HTTP to a host other than
  `localhost`, any `127.0.0.0/8` address or `[::1]`.

Ignored settings, each named with its setting in a startup warning (the value
is not logged) and left out of discovery: the parameters Browser sets for each
sign-in. These are `redirect_uri`, `state`, `nonce`, `code_challenge`,
`code_challenge_method` (`S256`), `response_mode`, `request` and `request_uri`
in `params` or `auth_params`; `client_id` and `response_type` (`code`) in
`auth_params`; and `grant_type`, `code`, `code_verifier`, `redirect_uri`,
`client_id` and `refresh_token` in `token_params`. Remove them from the
configuration to silence the warning.

Browser checks every sign-in before it uses a token: the response must carry
the state of the sign-in it started, for the same provider, issuer, client and
token endpoint (a response naming another provider or issuer is refused),
within ten minutes, and only once. When an ID token is returned it must name
the provider's issuer and the Browser client as audience, be unexpired and
carry the nonce of that sign-in. The ID token only supplies the name Browser
shows (`token_type_principal` and `principal`); it is never sent to the
database. A refused sign-in shows the reason on the connect form and never
connects.

A sign-in belongs to the database server it was started for, and Browser
presents its access token to that server only; connecting to another server
needs a sign-in there; a sign-in made over an encrypted connection (`+s` or
`+ssc` scheme) is never presented over an unencrypted one. A link that opens
Browser with `sso_redirect=<provider>` starts the sign-in on its own only with
the provider and the Bolt server that the serving server's own discovery
advertises (same host and port, and no weaker encryption). When the server
Browser would connect to came from anywhere else (`dbms`, `connectURL` or
`discoveryURL` in the link, or a server remembered from an earlier visit),
Browser opens the connect form instead, says which server the sign-in would be
for, and waits for the user to choose the provider. A server named by a
link is remembered for later visits only after the user connects to it on the
connect form; a connection Browser makes on its own does not count.

Browser offers, and remembers, the single sign-on providers of a Bolt server
only from that server's own discovery document: the document the server
answers at the root of its own host (path `/`, no query), which Browser itself
fetches without following a redirect, or, for the server that served Browser,
that server's discovery endpoint. Discovery from anywhere else, such as the
document a link's `discoveryURL` points to, can name the server to connect to,
but its providers are used only when it is served at the root of that server's
host name over the same encryption (HTTPS for a `+s` or `+ssc` Bolt address,
HTTP for a plain one; the port may differ). Browser does not read a
`discoveryURL` with another path or with a query at all, and a discovery
answer that redirects counts as no answer. A provider list in local storage is
kept only with the server it was accepted for; one stored by an earlier
Browser version is dropped and read again from the server's discovery.

When the server is not the one that served Browser, the connect form first
asks "Send your sign-in to <server>? ... Continue only if you trust it." and
shows no provider button until the user clicks Continue; nothing is sent to
the identity provider before that. The confirmation holds for that address
only: editing the address asks again. Each provider button then also shows the
host name of the identity provider the sign-in goes to.

Links that name another server are limited in the same way where Browser
remembers a username and password. When Browser keeps a native login
(`browser.retain_connection_credentials`), the password belongs to the Bolt
server it was entered for (host, port and whether the scheme
encrypts) and to its username. Browser connects with it on its own only to that
server as that user. A link that names another server with `dbms` or
`connectURL`, or another user, opens the connect form prefilled with the
link's address and no password, and the remembered username is not carried to
another server. A `discoveryURL` naming another server is used only when
Browser does not connect to the remembered server on its own: when that server
cannot be reached, or when Browser holds no password or single sign-on
session for it. Browser first connects to the remembered server when it can,
and otherwise opens the connect form for the discovery URL's server, without
the password. Editing the address on the connect form to
another server (another host or port, or a change between an encrypted and an
unencrypted scheme) empties the password field, so a password Browser filled
in is never sent to a server it was not entered for; type the password for the
new server. Local storage keeps the remembered server, username and
database until the user types a password and connects on the form. (As in
Neo4j's Browser, a password is written to local storage only after Browser has
connected and read the server's retention setting, so after a visit that did
not connect, the next visit asks for the password again.) A link that names the
remembered server itself still connects on its own, as before.

The connect form connects on its own without credentials (because the link
says `preselectAuthMethod=NO_AUTH`, or because the remembered connection uses
no authentication) only to the server that served Browser or the remembered
server. For a server named only by a link, the connect form opens with that
address and no authentication selected, and Browser connects when the user
clicks Connect.

Tokens are kept in Browser's memory only. They are not written to local
storage, session storage or the saved connection, whatever the server edition
or `browser.retain_connection_credentials` says. Session storage holds only the
pending sign-in (its state, nonce and PKCE verifier, no token). It is removed
when the callback is completed or refused, when the next sign-in starts, and
at the first page start after it is ten minutes old; a sign-in abandoned
without another page start stays until the tab is closed, and is refused as
expired if its callback arrives later. The callback parameters are removed from
the address bar and the tab's history entry at once.

Reloading the page, `:server disconnect`, or any other disconnect ends the
Browser session: its tokens are dropped, the connection and the drivers of
Browser's query workers are closed, and a new sign-in is needed. Disconnecting
is not signing out: the user stays signed in at the identity provider, and an
access token already issued stays valid at the database until it expires (see
"Revocation at the identity provider"). After `:server disconnect` the
disconnect frame says both, and names the identity provider's host.

When the server reports the access token expired (`TokenExpired`, for example
for the metadata Browser reads every 20 seconds, or for a statement that was
running at the token's deadline), or refuses it after Browser lost its
connection, Browser renews once with the refresh token and reconnects;
concurrent renewals share one request. The renewed token must be for the same
issuer and subject. A statement that ended with `TokenExpired` is not run again;
run it again yourself. A renewal that fails, cannot reach the identity
provider, returns another identity, or whose renewed token the database
refuses again ends the session without a further renewal or retry, and the
connect form says that the session ended. A disconnect, a new connection or a
new sign-in while a renewal or reconnection is in progress ends that renewal:
its late answer neither reconnects nor restores the session, and a sign-in
callback that arrives after the sign-in was used is refused. Browser's query
workers rebuild their database drivers whenever the credential changes, so a
renewed token or another user is never served by drivers opened with an
earlier one. An authorization denial (`Forbidden`) is shown with its statement
and never causes a renewal. Expiry and renewal semantics are otherwise those of
the token profile above.

Browser single sign-on requires the server's provider discovery to include the
provider's `issuer`, as DozerDB's does. It requires HTTPS for the Browser page
and for the identity provider's endpoints, except plain HTTP to the local
machine as above. Signing out of the identity provider from Browser is not
offered.

### Differences from Neo4j

DozerDB keeps Neo4j's setting names and concepts, so a Browser single sign-on
configuration written from the Neo4j Operations Manual (page "Single sign-on
integration") applies here. Where Neo4j's Browser behaviour is a weaker
security practice, DozerDB deviates. Each difference, why, and what to change:

- Implicit flow is refused at startup. Why: implicit flow returns tokens in
  the browser address and cannot bind them to the client that asked. Change:
  configure the identity provider client for Authorization Code with S256
  PKCE and set `auth_flow=pkce`.
- `code_challenge_method` must be `S256`; `plain` is refused at startup. Why:
  `plain` sends the verifier itself, so an intercepted authorization request
  is enough to redeem the code. Change: require S256 on the identity provider
  client.
- A client secret or assertion in `params`, `auth_params` or `token_params` is
  refused at startup, although Neo4j's documentation suggests `client_secret`
  in `token_params` for confidential clients. Why: discovery hands these maps
  to every Browser, so a secret there is public. Change: configure the Browser
  client as a public client without a secret.
- Browser connects with the access token as a bearer credential for its
  provider, never as a password and never with the ID token. Why: the ID token
  is meant for the client, not the database, and a password-shaped token can
  reach the wrong authentication provider. Change: make sure the access token
  carries the database audience (see the token profile above).
- Tokens are kept in memory only: reloading the page needs a new sign-in, the
  refresh token is not kept in session storage, and
  `browser.retain_connection_credentials` never retains a single sign-on
  credential. Why: storage readable by page script outlives the sign-in.
  Change: none.
- Browser always sets its own `state`, `nonce`, `response_mode` and PKCE values
  and checks the nonce, the response `iss`, the ID token's issuer, audience
  and expiry, and the provider against the server's current discovery. A
  configured value for a parameter Browser sets itself, or for `request` or
  `request_uri`, is ignored with a startup warning. Why: those values bind a
  response to the sign-in that asked for it. Change: remove the setting; an
  identity provider that requires a request object is not supported.
- The server's discovery includes the provider's `issuer`, and Browser
  requires it. Why: it is what Browser checks the response and the ID token
  against. Change: none on DozerDB servers.
- Identity provider endpoints must use HTTPS, except plain HTTP to
  `localhost`, any `127.0.0.0/8` address or `[::1]`. Why: the code, verifier and tokens
  cross these connections. Change: serve a remote development identity
  provider over HTTPS.
- Browser asks for the authorization response in the URL fragment
  (`response_mode=fragment`), where Neo4j's Browser received it in the query.
  Why: a query response reaches the database's HTTP server, its `http.log`
  when enabled, and Referer headers; a fragment stays in the browser. Change:
  none, if the identity provider honours `response_mode`; one that does not
  still works, as described above.
- A sign-in's access token is presented only to the database server the
  sign-in was started for, never over an unencrypted connection when the
  sign-in was made over an encrypted one. A link with `sso_redirect` starts
  the sign-in on its own only with the provider and Bolt server that the
  serving server's own discovery advertises. A link that names another server
  (`dbms`, `connectURL` or `discoveryURL`), or a server remembered from an
  earlier visit, stops at the connect form, which names that server; a server
  named by a link is remembered only after the user connects to it on the
  connect form. Why: otherwise a crafted link could send a signed-in user's
  access token to a server, or the user to a sign-in page, chosen by the
  link's author. Change:
  for another server, choose the provider on the connect form.
- A remembered native password is used on its own only for the Bolt server
  (host, port and encryption) and the username it was entered for. A link
  naming another server or user opens the connect form with that address and
  no password, and does not change the remembered server or user. Neo4j's
  Browser connects to the server a link names with the remembered username
  and password, without asking. Why: anyone can send such a link, and the
  password would go to their server, in clear text when the link's scheme is
  unencrypted. Change: none; to use the remembered login, open Browser without
  a link or with a link to the remembered server. For another server, type its
  password on the connect form.
- Editing the address on the connect form to another server (host, port, or
  encrypted versus unencrypted scheme) empties the password field. Neo4j's
  Browser keeps the password it filled in, and sends it to the new address on
  Connect. Why: the filled-in password was entered for the earlier server, and
  the user may not notice it is still there. Change: type the password for the
  new server.
- A link that names a server other than the one that served Browser or the
  remembered one, when the connect form would connect without authentication
  (the link says `preselectAuthMethod=NO_AUTH`, or the remembered connection
  uses no authentication), opens the connect form for that server and waits
  for the user to click Connect. Neo4j's Browser connects to it at once. Why:
  no credential is sent, but the session would run on a server the link's
  author chose, with that server's post-connect commands, and later queries
  would go there. Change: click Connect on the form, or open the link from the
  server you want to use.
- Single sign-on providers for a server come only from that server's own
  discovery (or, for the server that served Browser, its discovery endpoint).
  A `discoveryURL` document served by another host can name the server to
  connect to, but its providers are not offered, and a provider id it shares
  with the server's own provider never replaces that provider. Provider lists
  in local storage carry the server they belong to; lists without one, as
  earlier versions stored them, are dropped. For a server other than the one
  that served Browser, each provider button shows the identity provider's host
  name. Neo4j's Browser offers the providers of whatever discovery the link
  names for the server that discovery claims. Why: anyone can publish a
  discovery document naming your server, and its provider button would send
  you to their sign-in page under your provider's name. Change: serve the
  discovery document from the database server's own host, or open Browser
  from the server you want to use.
- Browser reads a server's discovery document only at the root of the
  server's host (path `/`, no query; any port), never through a redirect: a
  discovery answer that redirects counts as no answer, and a link's
  `discoveryURL` with another path or a query is not read at all. Neo4j's
  Browser follows redirects and reads a discovery URL with any path. Why: the
  discovery document, not the host name, defines a server's single sign-on
  buttons; otherwise any page, upload or redirect on the database's host name
  could define them. Change: point `discoveryURL` at the server's root (for
  example `https://db.example:7473/`) and serve discovery there without a
  redirect.
- For a server other than the one that served Browser, the connect form asks
  "Send your sign-in to <server>? ... Continue only if you trust it." and
  shows the provider buttons only after the user clicks Continue. Neo4j's
  Browser shows them at once. Why: a server can list your organisation's real
  identity provider and Browser client, so its button shows the genuine
  identity provider, and after the sign-in the access token goes to that
  server; DozerDB has no server-side list of servers allowed to receive
  sign-ins, so this confirmation is the defence. Change: click Continue only
  for a server you trust, or open Browser from the server you want to use.
- Browser renews an expired access token at most once per lost connection,
  and ends the session when that renewal fails or the database refuses the
  renewed token; every disconnect ends the session, and an answer that arrives
  after a disconnect is discarded. Neo4j's Browser renews again on each of up
  to ten reconnection attempts. Why: a token the database refuses is not
  repaired by renewing it again, and repeated renewals only repeat the
  refusal. Change: sign in again when the connect form says the session ended.
- A server other than the one that served Browser offers single sign-on
  providers only when its discovery advertises its Bolt address under the host
  name Browser fetched that discovery from. A server whose discovery advertises
  another host name (for example one set in `server.bolt.advertised_address`)
  offers no providers for that advertised address; Neo4j's Browser offers
  them. Why: Browser accepts a provider list only from the server's own host
  name, and discovery that names another host cannot be told apart from a
  document someone else published. Change: connect using the host name the
  server advertises, or open Browser from that server.

Kept as in Neo4j: the provider settings and their names, the `oidc-<name>`
provider identifiers, the discovery format Browser reads, and the redirect URI
`<Browser URL>?idp_id=oidc-<name>&auth_flow_step=redirect_uri`, so existing
identity provider registrations keep working.
