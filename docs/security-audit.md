# Security log

DozerDB writes security events to Neo4j's security log (`security.log`), as
Neo4j does: logins, administration commands, authorization denials, committed
policy changes, privileged actions and every refusal DozerDB adds. Each event
is written once, when it happens, through the `SecurityLogger` of
`server-logs.xml`. The log is the only place security events are kept. This
page covers the 5.26 line.

**No action is refused because of logging.** A logger that is switched off,
slow, full or failing never stops a login, a policy change, a procedure or a
schema change. Protect, rotate, retain and collect `security.log` as you would
on Neo4j; the shipped appender rolls at 20 MB and keeps 7 files.

Neo4j's settings apply unchanged: `dbms.security.auth_enabled` (the security
log is written when it is `true`, with the exception listed under
[Changes without an authenticated user](#changes-without-an-authenticated-user)),
`dbms.security.log_successful_authentication`, and the appender, level and
layout (text or the structured JSON layout) in `server-logs.xml`.

## What is logged

| Event | Entry | Level |
| --- | --- | --- |
| Successful login (unless `dbms.security.log_successful_authentication=false`) | `action=AUTHENTICATION_SUCCESS` | INFO |
| Failed login, native or OIDC, with its reason | `action=AUTHENTICATION_FAILURE` | ERROR |
| Authorization denial (a privilege the user lacks) | `action=AUTHORIZATION_DENIED` | ERROR |
| Administration command on `system`, as it is executed | `[user]: <the command>`, as Neo4j writes it | INFO |
| Initial user created at the first start | `CREATE USER neo4j PASSWORD ****** CHANGE REQUIRED`, as Neo4j writes it, beside the `local-bootstrap` entry for the committed change | INFO |
| Committed user, role, membership or privilege change, by a client or by in-process code | `action=<policy actions> ... policyRevision=<n> outcome=COMMITTED` | INFO |
| Call of an administrator procedure (`@Admin`, such as `dbms.listConfig`, `dbms.setConfigValue`, `db.clearQueryCaches`) | `action=<procedure> resource=procedure:<name>` or `resource=setting:<name>` | INFO, WARN when it failed |
| Committed index or constraint change by a user | `action=SCHEMA_CHANGE resource=create-index:<name>,...` | INFO |
| Committed database administration (create, start, stop, alter, drop) | `action=DATABASE_ADMINISTRATION` | INFO |
| Termination of another user's transactions | `action=TERMINATE_TRANSACTIONS resource=<transaction ids>` | INFO, WARN when the query failed |
| Close of another user's network connection (`dbms.killConnection`, `dbms.killConnections`) | `action=TERMINATE_CONNECTION resource=connection:<id>,user:<the connection's user>` | INFO |
| Account an upgrade kept as an administrator and no operator has reviewed, at every start | `action=UPGRADE_ACCESS_UNREVIEWED ... outcome=REVIEW_PENDING ... account=<name>` | WARN |
| Account an upgrade keeps suspended, and account whose stored home database takes effect at an upgrade; once, at the start that converts (see [upgrading an existing installation](security-migration.md#stored-suspensions-and-home-databases-take-effect)) | `action=UPGRADE_SUSPENSION_ENFORCED ... outcome=IN_EFFECT ... account=<name>`; `action=UPGRADE_HOME_DATABASE_APPLIED ... outcome=IN_EFFECT ... account=<name> homeDatabase=<database>` | WARN |
| Security records from another edition that the server ignores, at every start while they remain (see [upgrading an existing installation](security-migration.md#what-is-not-converted)) | `action=UPGRADE_IGNORED_STORED_POLICY ... outcome=IGNORED`, each kind of record with its count in `changes` | WARN |
| Refused removal of the last administrator | `outcome=REFUSED reason=LAST_ADMINISTRATOR` | WARN |
| Refused `dbms.setConfigValue` (unknown or static setting; TLS policy or early raw query logging in the hardened profile) | `outcome=REFUSED reason=UNKNOWN`, `NOT_DYNAMIC`, `HARDENED_TLS` or `HARDENED_RAW_LOGGING` | WARN |
| A client's procedure call that DozerDB cannot match to a registered procedure | `action=unknown resource=procedure:unknown outcome=REFUSED reason=UNCLASSIFIED_PROCEDURE` | WARN |
| Login attempt on the routing connector | `action=AUTHENTICATION_FAILURE reason=ROUTING_CONNECTOR` | ERROR |
| Transaction DozerDB terminates because its authorization ended: a policy change concerns its user, or its token expired (see [Requests after the authorization ended](#requests-after-the-authorization-ended)) | `action=TRANSACTION_TERMINATED resource=database:<name> outcome=REFUSED reason=AUTHORIZATION_ENDED` | WARN |
| Request DozerDB refuses in a transaction it has not terminated: a statement that does not start, a commit that is not made, a result that is no longer released | `action=STATEMENT`, `COMMIT` or `RESULT_RELEASE` with `resource=database:<name> outcome=REFUSED` and `reason=AUTHORIZATION_ENDED`, or `reason=ADMITTED_TIME_OVER` when a request found the transaction's timeout over before any other end | WARN |
| Import refused by the hardened profile (blocked address, also one found only when the socket of an HTTPS import connects; redirect; file outside the import directory) | `action=AUTHORIZATION_DENIED reason=HARDENED_IMPORT` | ERROR |
| Wrong current password in `ALTER CURRENT USER SET PASSWORD` | `action=AUTHORIZATION_DENIED reason=INVALID_CREDENTIALS`, with the user | ERROR |
| `ALTER CURRENT USER SET PASSWORD` by a user who did not log in natively (OIDC), which only native users may run | `action=AUTHORIZATION_DENIED reason=NOT_NATIVELY_AUTHENTICATED`, with the user and the provider | ERROR |

Calls of procedures that are not administrator procedures (for example
`dbms.queryJmx`, `dbms.showCurrentUser`, `db.labels` or a plugin's procedures)
are not logged, as in Neo4j. The one exception is the close of another
user's connection, described under
[Closed connections](#closed-connections). Ordinary reads and writes are not
security events; use the query log for them.

Neo4j's own DEBUG lines for the security log (the lookup of each user name a
client presents) are not written at any level: they repeat names an
unauthenticated client chooses. The attempted name of a failed login is in its
`AUTHENTICATION_FAILURE` entry, bounded and escaped.

Not logged as events of their own:

- Refusals that take Neo4j's form: administration syntax DozerDB does not
  support, the database limit, database management that the configuration
  blocks, and role administration on an installation without a policy. The
  administration command's entry and, where a privilege is missing, the
  denial are written as Neo4j writes them.
- Each further request of a transaction that already has its entry for an
  ended authorization, a transaction ended at its timeout by the transaction
  monitor, and work that was running when its authorization ended, which may
  have none; see
  [Requests after the authorization ended](#requests-after-the-authorization-ended).
- With `dbms.security.auth_enabled=false`, almost everything except policy
  changes; see
  [Changes without an authenticated user](#changes-without-an-authenticated-user).

## Administration commands

An administration command executed on `system` is written as Neo4j writes it:
the user and the command, with every password literal replaced.

```
2026-11-18 13:48:28.566+0000 INFO  [johnsmith]: CREATE USER janedoe SET PASSWORD '******' CHANGE REQUIRED
2026-11-18 13:48:32.753+0000 INFO  [johnsmith]: CREATE ROLE custom
2026-11-18 13:49:11.880+0000 INFO  [johnsmith]: GRANT ROLE custom TO janedoe
```

The entry is written when the command starts, so a command that is then
denied or fails has its entry too, followed by the denial. A parameter is
written by name (`$password`), never by value.

A user name from an identity provider may hold a C1 control, a line or
paragraph separator or a bidirectional control. In this line, as in every
other entry of the log, each such character is written as `\uXXXX` (see
[Differences from Neo4j](#differences-from-neo4j)).

## Committed policy changes

When a transaction that changes users, credentials, status, home database,
roles, memberships, privileges or provider links commits, DozerDB writes one
more entry that says what changed, in stable identifiers:

```
INFO  [johnsmith]: action=GRANT_ROLE eventId=6f0c... policyRevision=7 outcome=COMMITTED targets=[<user id>, <role id>]
```

`policyRevision` counts committed policy transactions; one transaction can
carry several actions. A change that is rolled back or refused has no such
entry, and neither has an `ALTER USER` that changes no stored value (it sets
the status, home database or password requirement the user already has): its
command entry is written, nothing is committed to the policy, and
`policyRevision` does not move. The entry is written after the commit and before the client is
answered. The structured layout adds a `dozerdb` object:

| Fields | Meaning |
| --- | --- |
| `schemaVersion`, `eventId`, `eventTime` | Contract version (2), UUID, UTC time of the change |
| `serverId`, `distributionVersion` | Originating server and distribution identity |
| `actor`, `provider`, `principalId`, `authenticatedPrincipalId` | Who made the change: the user, its provider and stable identity |
| `action`, `resources`, `targets`, `changes` | Semantic actions, resource category, stable affected IDs and allowlisted change descriptions |
| `policyRevision`, `outcome`, `reason` | Committed policy revision, `COMMITTED` and `POLICY_COMMIT` |
| `connectionId`, `transactionId`, `queryId` | Available correlation |

Unavailable values are `unknown`. Change descriptions identify user and role
IDs, the fields changed and the privilege's action, effect, scope, qualifier
and resource. Credential values, password hashes, query text, parameters and
authentication tokens are excluded. Untrusted strings are limited to 1,024
UTF-16 code units with a `[truncated]` suffix; control characters and
backslashes are escaped. Descriptions beyond 256 KiB for one transaction are
cut and end with `[truncated]`; the change itself is not affected.

## Changes without an authenticated user

Some policy changes are made by no user. They are logged like any other, with
an `actor` (and `provider`) that says where they came from.

| `actor` | When | `action` |
| --- | --- | --- |
| `local-bootstrap` | The first start creates the policy and makes the initial user an administrator. | `BOOTSTRAP` |
| `local-bootstrap` | A later start applies the initial password from `data/dbms/auth.ini` (`neo4j-admin dbms set-initial-password`, or the Docker image's `NEO4J_AUTH`), which Neo4j does while `neo4j` is the only user and still has the default password. | `NATIVE_USER_CHANGE,SET_PASSWORD,...` |
| `local-migration` | The explicit role migration of an upgraded installation. | `MIGRATE_POLICY`, `MIGRATE_USER` |
| `local-upgrade` | The first start of an upgraded installation keeps the access of its existing accounts (see [upgrading an existing installation](security-migration.md)). | `UPGRADE_GRANT_ADMIN` per account and `UPGRADE_POLICY`, once. At every start, one WARN entry `UPGRADE_ACCESS_UNREVIEWED` with `outcome=REVIEW_PENDING` per account not yet reviewed; it is a reminder, not a change, and carries the current policy revision. While security records from another edition remain, one WARN entry `UPGRADE_IGNORED_STORED_POLICY` with `outcome=IGNORED` at every start, also a reminder. At the converting start only, one WARN entry `UPGRADE_SUSPENSION_ENFORCED` per account kept suspended and one `UPGRADE_HOME_DATABASE_APPLIED` per account with a stored home database, both with `outcome=IN_EFFECT`; they record no change and carry the policy revision the conversion ended at. `local-migration` conversions write the same two entries. |
| `authentication-disabled` | A client changes users, roles or privileges while `dbms.security.auth_enabled=false`. `source` holds the client's protocol and address. | The action of the change, such as `CREATE_ROLE` or `GRANT_ROLE` |
| `in-process` | Code inside the server changes users, roles or privileges in a transaction of its own while the server runs with authentication enabled (see [in-process code](#in-process-code)). | The action of the change |

Startup with authentication disabled also writes a warning to `neo4j.log`,
`debug.log` and `security.log`. On an installation that has never run with
authentication enabled there is no policy yet, so such an entry has
`policyRevision=-1`.

With authentication disabled, these policy changes, the startup warning and
the server's own entries for [dropped databases](#dropped-databases) are
the only entries. Not logged in this mode:

- logins, denials and requests after an authorization ended: nobody logs in,
  nothing is denied and no authorization exists that could end;
- administration commands as Neo4j writes them (the entry with the command
  text); a command that changes a user, role or privilege still has its
  policy-change entry;
- calls of administrator procedures, the `dbms.setConfigValue` refusals
  included;
- schema changes and database administration, which are logged for a user
  and have none here;
- terminated transactions and closed connections: without users no
  transaction or connection is another user's.

Neo4j writes no security log at all in this mode. The hardened profile does
not start with authentication disabled.

## Privileged actions and refusals

Administrator procedures, schema changes, database administration,
termination of another user's transactions and the refusals listed above are
written as:

```
INFO  [neo4j:neo4j]: action=dbms.setConfigValue resource=setting:db.logs.query.threshold outcome=COMPLETED reason=PRIVILEGED_ACTION eventId=...
WARN  [desk:desk]: action=DROP_USER resource=native-policy outcome=REFUSED reason=LAST_ADMINISTRATOR eventId=...
```

The bracket holds the authenticated and the executing user. `outcome` is
`COMPLETED` (the call returned), `COMMITTED` (the transaction committed),
`FAILED` (it failed and may have had effects: inspect the actual state) or
`REFUSED` (nothing was done, or nothing more).

An administrator procedure that has started can be turned away before a
later step, after its `COMPLETED` entry: with `reason=AUTHORIZATION_ENDED`
when the caller's authorization ended in between (the policy changed, a
token expired), and with `reason=POLICY_CHANGE_PENDING` when a policy change
that concerns the caller was committing at that moment and the call can be
retried. A call made after the authorization ended does not start; the
refusal of its statement is described under
[Requests after the authorization ended](#requests-after-the-authorization-ended).
A `resource` longer than 1,024 characters is cut and ends with
`[truncated]`. The structured layout adds a `dozerdb` object with the same
identity, correlation and server fields as a policy change. Arguments,
setting values, query text and parameters are never written.

A termination is written when its query ends. The entry names each
transaction of another user that the caller may terminate, as the request
found it; the transaction IDs are split over as many entries as needed so
that none is cut. `outcome=FAILED` with `reason=EFFECTS_POSSIBLE` means the
query failed, and some of the named transactions may have been terminated
(see the note for alert rules below). Targets whose transactions could not
be looked up are written in separate entries with
`reason=TARGETS_UNRESOLVED`, and `outcome` says whether the query completed
or failed. A request with a malformed transaction ID terminates nothing and
has no entry.

A client's procedure call that DozerDB cannot match to a registered procedure
is refused before it runs, with `reason=UNCLASSIFIED_PROCEDURE`. This guards
the checks above: every administrator procedure a client calls is logged and
stops when the caller's authorization ends. Code inside the server is not
refused this way.

For `dbms.setConfigValue`, failure messages identify the declared setting and
possible effects without exposing parser or listener exception trees. A
failed listener can leave the new value applied, so inspect the current
setting after a `FAILED` entry.

**Alert rules that cover both release lines.** A termination whose query
fails afterwards (for example `TERMINATE TRANSACTIONS ... YIELD ... RETURN`
with an expression that fails) is worded differently on the two lines,
because each line states what it can observe:

| Release line | Entry for a termination whose query fails afterwards |
| --- | --- |
| Calendar (2026.x) | INFO, `outcome=COMPLETED reason=PRIVILEGED_ACTION`: the command had run when the query failed |
| LTS (5.26) | WARN, `outcome=FAILED reason=EFFECTS_POSSIBLE`: the transactions it names may have been terminated |

Neo4j writes neither entry. A rule that must catch every termination on
both lines matches `action=TERMINATE_TRANSACTIONS` whatever the outcome and
level.

### Requests after the authorization ended

A transaction's authorization ends when a policy change concerns its user,
or its token expires or the key that signed the token is withdrawn (see
[which open work a policy change ends](security-administration.md#which-open-work-a-policy-change-ends)).
Such a transaction has one entry, with the user, the connection, the
transaction and, where one is running, the query:

```
WARN  [janedoe:janedoe]: action=TRANSACTION_TERMINATED resource=database:sales outcome=REFUSED reason=AUTHORIZATION_ENDED eventId=...
WARN  [janedoe:janedoe]: action=STATEMENT resource=database:sales outcome=REFUSED reason=AUTHORIZATION_ENDED eventId=...
WARN  [janedoe:janedoe]: action=COMMIT resource=database:sales outcome=REFUSED reason=AUTHORIZATION_ENDED eventId=...
WARN  [janedoe:janedoe]: action=RESULT_RELEASE resource=database:sales outcome=REFUSED reason=AUTHORIZATION_ENDED eventId=...
```

| `action` | What the entry reports |
| --- | --- |
| `TRANSACTION_TERMINATED` | DozerDB terminated the open transaction when the policy change was published or, through the transaction monitor, when the token expired. It is written at that moment, whether or not the client sends another request, and stands for every request of the transaction that is refused afterwards. `outcome=REFUSED` says that the transaction's remaining work is refused: what it had not committed is rolled back. |
| `STATEMENT` | A statement that did not start, in a transaction DozerDB had not terminated. |
| `COMMIT` | A commit that was not made, in such a transaction: the transaction's own changes were not committed. Effects that were committed independently of it, such as an inner transaction or an automatically created name, may remain (see [ordering with a policy change](security-administration.md#ordering-with-a-policy-change)). |
| `RESULT_RELEASE` | A result whose next record or summary was not released, in such a transaction; records released earlier are not retracted. |

The usual entry is `TRANSACTION_TERMINATED`: after a role is revoked, the
client's next `RUN`, `PULL` or `COMMIT` in an open transaction fails with
`Neo.ClientError.Security.AuthorizationExpired` (`TokenExpired` after a
token's expiry), and the entry was written when the transaction was
terminated. The three request entries are written where the authorization
refuses a request of a transaction that was not terminated: a request that
arrives at a token's expiry before the transaction monitor has run (every
two seconds by default); a request after the key that signed the token
was withdrawn; a statement that arrives after a policy change ended the
transaction's authorization and before DozerDB terminated the transaction
(the client is still told `Neo.ClientError.Security.AuthorizationExpired`);
and a later statement of a transaction that itself changed its user's
policy, such as `ALTER CURRENT USER SET PASSWORD` in an explicit
transaction, which ends the transaction's authorization without
terminating it until the next policy change (the statement is answered
`Neo.ClientError.Security.AuthorizationExpired` as well).

A transaction has one of these entries with `reason=AUTHORIZATION_ENDED`,
whichever comes first; an administrator procedure that is turned away
before a later step has its own entry besides, as described above.
Statement text, parameters, tokens and records are never written. An alert
rule for ended authorizations matches
`outcome=REFUSED reason=AUTHORIZATION_ENDED` whatever the action.

These entries are written at WARN by the thread that terminates the
transaction or refuses the request, before the client is answered. They do
not pass through the
[authentication-event queue](#authentication-event-queue-and-health), so a
full queue drops none of them. A `SecurityLogger` set to WARN still receives
them; one set to ERROR leaves them out, as it does every WARN entry of this
page.

Two other reasons use the request entries and are not ended authorizations:

- `reason=ADMITTED_TIME_OVER`: a request found the transaction's timeout
  over before any other end; a policy change or the withdrawal of the key
  may have followed. The entry is written only for a request that arrives
  after the timeout and before the transaction monitor has ended the
  transaction, at most once for a transaction.
- `reason=POLICY_CHANGE_PENDING`, on `RESULT_RELEASE`: a policy change that
  concerns the user was committing at that moment, and the client can
  retry. It is written at most once for a transaction and does not replace
  the entry of a later end.

**How many entries a change writes.** One for each open transaction the
change ends, written when the change is published; never more than the
transactions that were open. The cases that write many at once:

- A change to a role's privileges, or to a role many users hold, ends every
  open transaction of every user who holds the role.
- A policy change made by in-process code through the kernel API (see
  [In-process code](#in-process-code)) ends every open client transaction,
  whichever user it belongs to.

A client cannot multiply the entries by repeating a request: a transaction
has one entry, and a terminated transaction has to be begun again before a
later change can reach it.

Not written:

- **A transaction ended at its timeout.** The transaction monitor ends it
  with the timeout's status, as in Neo4j, and it has no entry; nor has a
  transaction an administrator terminates, which has the
  `TERMINATE_TRANSACTIONS` entry of that command.
- **Work that was already running.** A statement that fails in the middle
  because its authorization ended while it ran may have no entry of its
  own; its transaction has the entry described above.
- **A new transaction.** A transaction begun after a role was revoked runs
  with the user's current privileges; what it may no longer do is an
  ordinary `AUTHORIZATION_DENIED`. A login or a new transaction with an
  expired token is logged as a denial with `reason=TOKEN_EXPIRED`.

### Dropped databases

When the server itself completes a committed `DROP DATABASE` or `CREATE OR
REPLACE DATABASE` whose files were left on disk (see
[administration privileges](security-administration.md#ordering-with-a-policy-change)),
it writes entries with no user; the bracket holds `local-recovery`:

```
INFO  [local-recovery:local-recovery]: action=DROPPED_STORE_DELETION resource=sales outcome=COMPLETED reason=DROP_COMMITTED eventId=...
WARN  [local-recovery:local-recovery]: action=DROPPED_STORE_DELETION resource=sales outcome=FAILED reason=EFFECTS_POSSIBLE eventId=...
WARN  [local-recovery:local-recovery]: action=DROPPED_STORE_OPEN resource=sales outcome=REFUSED reason=DROPPED_STORE_REMAINS eventId=...
WARN  [local-recovery:local-recovery]: action=DROPPED_STORE_OPEN resource=sales outcome=REFUSED reason=DROPPED_STORES_UNREADABLE eventId=...
```

`resource` is the database name. `DROPPED_STORE_DELETION` is written at
startup and before the name is reused: `COMPLETED` when the dropped
database's files are gone and the record is closed, `FAILED` when they could
not all be deleted (some may have been) or, when the database's store
directory is a symbolic link a drop refuses, were not deleted at all; that
refusal also has its own entry, `outcome=REFUSED` with
`reason=DATABASE_DIRECTORY_LINKED`, written before the command commits when
the link is already there (naming the user) or by the server after it.
`DROPPED_STORE_LINK` is written at WARN, with the path in `target`, when a
drop removes a linked transaction-log or scripts directory as a link and
keeps what it points to (`LINK_REMOVED_TARGET_KEPT`), or deletes the
directory outside the home and the server's directories that the store
directory was a link to (`LINK_TARGET_DELETED`):

```
WARN  [neo4j:neo4j]: action=DROPPED_STORE_DELETION resource=sales outcome=REFUSED reason=DATABASE_DIRECTORY_LINKED eventId=...
WARN  [local-recovery:local-recovery]: action=DROPPED_STORE_LINK resource=sales outcome=COMPLETED reason=LINK_REMOVED_TARGET_KEPT target=/mnt/logs/sales eventId=...
WARN  [local-recovery:local-recovery]: action=DROPPED_STORE_LINK resource=sales outcome=COMPLETED reason=LINK_TARGET_DELETED target=/mnt/stores/sales eventId=...
```

`DROPPED_STORE_OPEN` with
`outcome=REFUSED` is written each time a database is not opened, with
`reason=DROPPED_STORE_REMAINS` because files of a dropped database of that
name remain, or with `reason=DROPPED_STORES_UNREADABLE` because the records of
dropped databases could not be read from the system database. A drop whose files are
deleted by the command itself has only the command's own entries.

`DROP DATABASE ... DUMP DATA` adds entries of the same form for its dump,
whether the command itself or the server later writes it:

```
INFO  [local-recovery:local-recovery]: action=DROPPED_STORE_DUMP resource=sales outcome=COMPLETED reason=DROP_COMMITTED eventId=...
WARN  [local-recovery:local-recovery]: action=DROPPED_STORE_DUMP resource=sales outcome=FAILED reason=DUMP_NOT_WRITTEN eventId=...
WARN  [local-recovery:local-recovery]: action=DROPPED_STORE_DUMP resource=sales outcome=FAILED reason=NO_STORE_FILES eventId=...
WARN  [neo4j:neo4j]: action=DROPPED_STORE_DUMP resource=sales outcome=REFUSED reason=DUMPS_DIRECTORY_UNUSABLE eventId=...
WARN  [neo4j:neo4j]: action=DROPPED_STORE_DUMP resource=sales outcome=REFUSED reason=DUMPS_DIRECTORY_FULL eventId=...
WARN  [neo4j:neo4j]: action=DROPPED_STORE_DUMP resource=sales outcome=REFUSED reason=DATABASE_DIRECTORY_LINKED eventId=...
```

`COMPLETED` means the dump exists and the files are deleted next.
`DUMP_NOT_WRITTEN` means the dump could not be written after the command
committed, that the store directory is gone while its transaction logs
remain, or that the transaction-log directory has become a symbolic link
since the command was checked: the files are kept and the name stays
closed. `NO_STORE_FILES` means
the database had neither a store directory nor transaction logs left, so there
was nothing to dump. `REFUSED` is written before the command commits, when the
dumps directory cannot be created or written to (`DUMPS_DIRECTORY_UNUSABLE`),
has less free space than the database's files take
(`DUMPS_DIRECTORY_FULL`), or when the database's transaction-log directory
is a symbolic link or its store directory is one that a drop refuses
(`DATABASE_DIRECTORY_LINKED`): nothing changed. A refusal names the user who ran
the command, with the fields of any other refusal. The other entries name no
user, because the server may write the dump later; the command's own entry,
written just before, names the user who ran it.

### Closed connections

`dbms.killConnection` and `dbms.killConnections` are not administrator
procedures. As in Neo4j, an administrator may close any connection and every
user may close a connection of its own; the rule is unchanged. When a
connection of another user is closed, DozerDB writes one entry per
connection, naming the caller, the connection and the connection's user:

```
INFO  [neo4j:neo4j]: action=TERMINATE_CONNECTION resource=connection:bolt-52,user:janedoe outcome=COMPLETED reason=PRIVILEGED_ACTION eventId=...
```

The entry is written as soon as the connection has been closed, whether or
not the caller goes on to read the rows. A connection that has not logged on
yet, or has logged off, has no user name; its entry reads `user:unknown`.
Closing a connection of your own writes nothing, and neither does an ID
that names no connection. A caller who is neither an administrator nor the
connection's user is refused, as in Neo4j: the connection stays open and the
refusal is an `AUTHORIZATION_DENIED` entry. The caller's row for that ID
reads `No connection found with this id`, with user `n/a`, as for an ID that
names no connection, and `dbms.killConnections` goes on with the remaining
IDs in order; see [Differences from Neo4j](#differences-from-neo4j).

## In-process code

Code that runs inside the server with a transaction of its own (a plugin's
trigger or background job, an unmanaged extension, an embedded application
calling `beginTx()`) has full access, as in Neo4j, in the default and the
hardened profile alike: it is never refused for lack of a user, and its
procedure calls are not checked against anyone's privileges. Installing such
code is the operator's trust decision.

What such code changes in the security policy takes effect like an
administrator's change. A user, role, membership or privilege change it
commits takes the next policy revision, ends every lease admitted under the
earlier revision, and is logged as a committed policy change attributed to
`in-process`. Ending the leases means that every client's open transactions
and results end, not only those of the users the change concerns (as only
theirs would after a client's change); clients retry. A plugin that changes
the policy often therefore ends every client's open work each time. The
check that keeps a client from removing the last administrator does not
apply to it, and its administration commands are logged with an empty user.
Code that changes policy records through the kernel API directly, in a
transaction that has no transaction facade, is trusted in the same way: such
a change is not logged and takes no policy revision, as Neo4j logs nothing
for it.

Two checks apply to every caller, in-process code included: in the hardened
profile `dbms.setConfigValue` refuses a change of a TLS policy setting and of
early raw query logging, and it refuses an unknown or static setting in both
profiles. Control which code loads and what it
may reach with Neo4j's `dbms.security.procedures.allowlist` and
`dbms.security.procedures.unrestricted`; see
[Client routes, imports and plugins](routes-imports-and-plugins.md).

## Authentication and authorization denials

Native Bolt and HTTP authentication emits `AUTHENTICATION_SUCCESS` or
`AUTHENTICATION_FAILURE`. Rejected database admission and kernel authorization
checks emit `AUTHORIZATION_DENIED`. The provider interface also supports
`TRUST_FAILURE`; this does not enable or validate an external identity provider.

`dbms.security.log_successful_authentication` defaults to `true`. Setting it to
`false` suppresses successful-login output only, including the successful but
password-change-required outcome. Failures, denials, administration commands
and policy changes remain logged. Restart to change this setting.

These events use the configured `SecurityLogger` and text/JSON layouts. Their
compatibility with the Neo4j 5.26 Operations Manual's **Configure the security
log** is
**Partial**: the common fields (`type`, `source`, `database`,
`authenticatedUser`, `executingUser`, `message`) and the configured
destination and layout are Neo4j's, while the message wording, action names
and the `dozerdb` fields are DozerDB's, with explicit action, outcome and
reason; Enterprise message wording is not claimed. Administration commands
are the exception: their entries are Neo4j's own.

A successful login is logged at INFO. A failed login, a denial and a trust
failure are logged at ERROR, the level at which Neo4j writes a denial. A
`SecurityLogger` set to WARN or ERROR in `server-logs.xml` therefore still
receives every failed login, denial and trust failure (the refusals below
are a separate kind of entry), and leaves out successful logins,
administration commands and committed changes, which are INFO. Only a level
above ERROR (`FATAL`, `OFF`) leaves failures and denials out.

The refusals DozerDB writes as privileged-action entries (`outcome=REFUSED`,
such as a transaction terminated because its authorization ended, or a
refused removal of the last administrator) and failed privileged actions are
WARN. A `SecurityLogger` at WARN receives them; one at ERROR leaves them out.

The JSON `dozerdb` extension is version 1 and includes `eventId`, UTC capture
time, server/distribution identity, provider, authenticating/executing identity,
policy revision and available correlation. Text includes the action, outcome,
reason, attempted user, provider, database, source, connection ID, process ID,
sequence, capture time, principal IDs and delivery/gap metadata.

`attemptedUser` is unverified client input, not authenticated provenance. Failed
logins have unknown authenticated/effective identities. Accepted native logins
include stable principal IDs. Kernel denial callbacks provide names and
connection/database facts; where they do not supply stable IDs or revision,
those remain `unknown` and `-1` respectively. DozerDB does not look up a possibly
renamed or replaced user to invent the original principal. Correlate the
connection with its authentication event when available. HTTP connections may
have no connection ID. Session, query and transaction IDs are `unknown` at these
ordinary-event boundaries. They must not be inferred from unrelated transactions.

Only selected facts enter the recorder. Authentication maps, credentials,
exception messages, headers, raw statements, parameters, client agents and
request URIs are excluded. Untrusted strings are bounded to 256 UTF-16 code
units, with an explicit truncation suffix. Control/format characters, surrogate
units, backslashes, quotes and attribution delimiters are escaped. Bounded
representations preserve evidence structure even for hostile names.

## Authentication-event queue and health

**No login or denial line is left out because the server is busy.**
Authentication and denial events pass through a memory queue, so that a slow
log does not delay a login. `dbms.security.authentication_event_queue_capacity`
defaults to 256 and permits 16–4,096 queued events, plus one in flight. Restart to
change it. A single worker appends at most 32 events per batch and retries a
failed append with 0.5–5 second bounded backoff.

A queued event is written shortly after the client gets its answer, not
before it as on Neo4j. It is lost if the process is killed first.

When the queue is full, an event is not queued and not dropped: the thread
that raised it writes it to the log before the client gets its answer, as
Neo4j writes every line. That holds for a successful login as for a failed
login, a denial or a trust failure. A flood therefore runs at the speed of
the log, and a log that stops accepting writes holds logins and refused
requests until it accepts them again. Nothing is refused and no denial
becomes a grant.

A line written this way can precede older events that are still queued. Every
line carries `processId` and `sequence`, the order in which the events
happened; sort on them to restore that order. No event is written twice
because the queue was full, and a successfully appended event retains its ID
through retries. An append that took effect before reporting failure can
produce a duplicate.

An event is dropped, and counted, only when it cannot be written:

- The log rejects a line written by the thread that raised it (the appender
  throws). The request still gets its answer; the event is counted as
  dropped and as a delivery failure, and the health reason is
  `LOG_REJECTED_LINE`.
- The server stops while the log still holds the worker. When the server
  stops it writes the events still queued, once each. If the worker has not
  come back from the log after 5 seconds, the stop does not wait for a log
  that may never answer: the events left in the queue are counted as dropped
  and not written.
- The event itself could not be captured.

Policy changes, administration commands, privileged actions and the entries
for [requests after the authorization ended](#requests-after-the-authorization-ended)
do not use this queue; they are always written by the thread that performs
or refuses them, before the client is answered. A hardened import's refusal
is a denial and uses the queue like any other.

An administrator can inspect read-only health on `system`:

```cypher
CALL dozerdb.security.authenticationHealth()
```

| Column | Meaning |
| --- | --- |
| `observed` | Events given a sequence number: every login, denial and trust failure, except those counted in `suppressed`. |
| `appended` | Events the logger accepted, from the queue or from the thread that raised them. |
| `synchronous` | The part of `appended` written by the thread that raised the event, because the queue was full or the server was stopping. |
| `dropped` | Events not written: events the log rejected when written by the thread that raised them, events left in the queue by a stop that could not wait for the log, and events that could not be captured. A full queue alone drops nothing. |
| `suppressed` | Events the configuration leaves out: successful logins with `dbms.security.log_successful_authentication=false`, and events whose level the `SecurityLogger` does not write (successful logins above INFO, failures and denials above ERROR). They get no sequence number. |
| `deliveryFailures` | Appends the log rejected. The worker retries its event; an event written by the thread that raised it is not retried and is also counted in `dropped`. |
| `queued`, `inFlight`, `capacity` | The queue now: waiting events, the one the worker holds, and the configured capacity. |

At any moment `observed = appended + dropped + queued + inFlight`; once the
queue is empty, `observed = appended + dropped`. The result also
reports process identity, status and a sanitized reason: `NONE`, `STOPPED`,
`DELIVERY_UNAVAILABLE` (the worker's last append was rejected),
`LOG_REJECTED_LINE` or `CAPTURE_FAILED` (an event could not be captured).
`firstGapSequence` and `lastGapSequence` bound the missing sequence numbers;
not every sequence between them is necessarily missing. Delivered events carry
these bounds and `droppedBeforeAppend` so a recovered output stream exposes gaps.
Historical drops keep status `DEGRADED` for the lifetime of that process, even
when delivery resumes. Unavailable delivery also reports `DEGRADED`. Lines
written by the thread that raised them do not change the status: nothing is
missing.

These counters are not persistence acknowledgments. The queue and counters do
not survive restart; `previousProcessLoss=UNKNOWN` explicitly describes that
limit. Every process gets a new ID. There is no replay of events lost during
process termination, no collector acknowledgment, and no guarantee that a
logging backend reports every suppressed I/O failure. Use log-file
protection, rotation/retention and external collection appropriate to the
deployment.

## Diagnostic credential protection

Bolt DEBUG diagnostics retain request types, connection identity and timing,
with request contents omitted. Internal decoded protocol logging omits request
contents the same way (`>>> RunMessage[contents omitted]`), and omits reply
contents too. A reply entry keeps its type and non-sensitive metadata only:

- `<<< SUCCESS [contents omitted; metadata keys: fields, t_first]`: the names
  of the metadata entries in sorted order, without their values;
- `<<< FAILURE [contents omitted; code: Neo.ClientError.Statement.SyntaxError,
  gql_status: 50N42, fatal: false]`: the status code, GQLSTATUS and fatal
  flag, with `absent` for a missing code or GQLSTATUS;
- `<<< IGNORED`: logged bare, as it carries no contents.

Clients still receive the full replies. `RECORD` replies reach the decoded
logger already encoded and are logged like raw bytes. Internal raw
protocol logging retains direction, remote address and byte count with an
explicit `[contents omitted]` marker (`<<< Blob (40 bytes): [contents
omitted]`); it does not dump packet bytes. Neo4j writes every reply in full
(see [Differences from Neo4j](#differences-from-neo4j)).
The upstream raw logger still temporarily constructs a payload-sized
hexadecimal string before the output is omitted. This protects emitted
diagnostics; it does not bound that upstream allocation or prevent temporary
credential representations in memory. The bounded event-recorder guarantees
above apply separately. This is a deliberate internal diagnostic difference,
independent of the public query-log settings and their failure-isolation contract.

Two diagnostics outside protocol logging are protected the same way, at every
log level and whether or not protocol logging is on, within the limits listed
after them:

- **A failure the client never read.** When a client disconnects before the
  server can send a `FAILURE`, the server reports it at WARN in `debug.log`.
  DozerDB writes the reply as it would be logged above, followed by the type
  of the write failure and the class names of the failure's cause chain,
  without messages or stack traces:
  `Unable to send error back to the client: FAILURE [contents omitted; code:
  Neo.ClientError.Statement.SyntaxError, gql_status: 50N42, fatal: false];
  write failure: io.netty.channel.StacklessClosedChannelException; failure
  types: ...TransactionStateTransitionException, caused by
  ...StatementExecutionException, caused by org.neo4j.exceptions.SyntaxException`.
  The class names show where a server-side error came from without repeating
  its message.
  The connection keeps that write failure as the cause of its later write
  failures, so a later entry from any logger can carry the same statement,
  including the `Terminating connection due to network error` warning in
  `neo4j.log`. DozerDB writes such an entry with its message and the class
  names of the exception chain only (`[exception contents omitted:
  ...BoltStreamingWriteException, caused by ...]`). Other exceptions keep
  their messages and stack traces.
- **The Query API's internal Bolt client.** The Query API reaches the database
  through an in-process Bolt client, which logs every message it sends
  (`C: ...`) and every reply (`S: ...`) at DEBUG. DozerDB keeps the message
  type and omits the contents: `C: RunWithMetadataMessage[contents omitted]`,
  `S: SUCCESS [contents omitted; metadata keys: fields, t_first]`,
  `S: RECORD [contents omitted]`, `S: FAILURE [contents omitted; code:
  Neo.ClientError.Statement.SyntaxError]` and `S: IGNORED`. Handshake entries
  carry protocol versions only and are unchanged. The default log
  configuration keeps `debug.log` at INFO, so these entries appear only after
  an administrator lowers the level.
  After a fatal error on its channel, the same client writes each reply it
  then ignores as a hexadecimal dump at WARN, which `debug.log` receives at
  the default level. DozerDB keeps that warning up to `Message:` and writes
  `[contents omitted]` in place of the dump. The client's decoding and
  encoding failures put a reply's hexadecimal dump or a request's statement
  into their messages (`Failed to read inbound message:` and `Failed to
  write outbound message:`). An entry from any logger is written with its
  message and the class names of its exception chain only when the chain
  holds one of the client's own failures:
  - an exception whose message contains `inbound message:` or
    `outbound message:`; or
  - a Netty decoding or encoding failure (`DecoderException`,
    `EncoderException` or another `CodecException` subclass) that a logger
    under `org.neo4j.bolt.connection.` writes, or whose stack trace, or that
    of one of its causes, has a frame of a class under
    `org.neo4j.bolt.connection.` (the client) or
    `org.neo4j.server.queryapi.driver.` (the Query API's driver setup).

  Such a failure handed to a logger as a format argument, as Netty's own
  loggers do, is replaced by the same class names. The Bolt server's own
  decoding and encoding failures, for example `Failed Bolt handshake` and
  `Fatal error occurred when handling a client connection`, keep their
  message and stack trace as in Neo4j, unless an exception message in their chain contains
  `inbound message:` or `outbound message:`, or their stack trace passes
  through the client's classes.

The protection of later entries has two limits:

- The check walks at most 64 exceptions of a chain, counting causes and
  suppressed exceptions. An exception with more than 64 is not checked in
  full, so it is written by class names on every logger, whether or not it
  carries an undelivered failure or a client failure. An exception whose
  message cannot be read is written the same way: when in doubt, contents
  are omitted.
- The server attaches the undelivered failure to the write failure and then
  writes its warning. An entry that another thread writes from that same
  exception in the instant between those two steps is not recognised and is
  written in full.

Neither change alters what a client receives: Bolt and Query API replies carry
the full records and failure messages.

Authentication credentials remain outside query-log entries, including when
opt-in early raw query logging is selected. This does not make arbitrary raw
query text safe: early raw query logging can still expose password literals in
administration statements. Keep it disabled where credentials may occur in
query text. Raw protocol capture (`internal.server.bolt.protocol_capture`) is a
separate internal traffic-capture facility, not the sanitized logging output
described here: it writes the traffic itself. The
[hardened profile](secure-connectors.md) (`dbms.security.hardened=true`)
refuses to start with `db.logs.query.early_raw_logging_enabled=true`,
`internal.server.bolt.protocol_logging=true` or
`internal.server.bolt.protocol_capture=true`, and refuses any change or reset of
`db.logs.query.early_raw_logging_enabled` through `dbms.setConfigValue`.
Outside the profile nothing refuses these settings, so leave them at their
defaults (off) wherever credentials can occur.

## Differences from Neo4j

DozerDB keeps Neo4j's security-log destination, layouts and common field
names, so the Neo4j 5.26 Operations Manual's **Configure the security log**
applies. It differs in these places, each to log a security event Neo4j does
not, to keep secrets out of logs, or (a refused connection close) to keep a
user's name from other users. The diagnostic differences change
internal logs only. Except for the refused close, what a client receives over
Bolt or the Query API is unchanged:

- **Committed policy changes.** Neo4j logs the administration command.
  DozerDB logs the command the same way and adds an entry for the committed
  change, with the policy revision and the stable IDs of what changed. Why: a
  command's text does not say whether it committed or which accounts it
  reached. A command that changes no stored value has the command entry only.
- **Administrator procedures, schema changes, database administration and
  transaction termination.** The Neo4j 5.26 Operations Manual's **Configure
  the security log** lists logins, administration commands and authorization
  failures. DozerDB also logs these privileged actions. Why: they change what
  the server does or stop another user's work.
- **Characters that change how a line reads.** Neo4j writes a user name into
  its lines as it is. DozerDB writes a C1 control or DEL (U+007F to U+009F), a
  line or paragraph separator (U+2028, U+2029) and a bidirectional control
  (U+061C, U+200E, U+200F, U+202A to U+202E, U+2066 to U+2069) as `\uXXXX`,
  in the user of a line and in its text, in the plain and the JSON layout.
  Every other character is written unchanged. Why: a name an identity
  provider supplies may hold these characters, and a reader that honours them
  would see one entry as two, or its parts in another order. The hardened
  profile refuses such a name at login (see
  [OIDC authentication](oidc-authentication.md#differences-from-neo4j)).
- **Closed connections of other users.** Neo4j logs a refused
  `dbms.killConnection` or `dbms.killConnections` and writes nothing when
  an administrator closes another user's connection. DozerDB also logs each
  connection of another user that was closed. Who may close a connection is
  unchanged. Why: closing a connection ends another user's session and
  rolls back its open transactions.
- **A refused close is answered as an unknown ID.** Neo4j 5.26 fails a
  refused `dbms.killConnection` or `dbms.killConnections` with an
  authorization error that names the user who holds the connection, and
  `dbms.killConnections` stops at that ID. DozerDB answers the refused ID
  with the `No connection found with this id` row (user `n/a`), goes on with
  the remaining IDs, and keeps Neo4j's `AUTHORIZATION_DENIED` entry; later
  Neo4j releases answer the same way. Who may close a connection is
  unchanged. Why: connection IDs are sequential, and `dbms.listConnections`
  hides other users' connections, so the error let any user learn who holds
  each connection by trying IDs.
- **DozerDB's refusals.** The refusals DozerDB adds (last administrator,
  `dbms.setConfigValue` checks, routing connector logins, hardened imports
  including the address check when an HTTPS import connects, a transaction
  terminated because its authorization ended, and a statement, commit or
  result refused for that reason in a transaction that was not terminated)
  are each logged; Neo4j has no such refusals and never terminates a
  transaction for a policy change or a token's expiry. A transaction has one
  entry for its ended authorization: the requests refused after its
  termination, which Neo4j's own check turns away, add none. The exceptions
  follow Neo4j's own form and have no entry of their own: unsupported
  administration syntax, the database limit, management blocked by
  configuration, and role administration without a policy. Why: a refusal
  that DozerDB adds is otherwise invisible to an operator, while the others
  are reported as Neo4j reports them.
- **A procedure call DozerDB cannot identify is refused.** Neo4j runs every
  procedure call its registry resolves. DozerDB refuses a client's call that
  it cannot match to a registered procedure, with
  `reason=UNCLASSIFIED_PROCEDURE`. Why: whether a call is logged as an
  administrator procedure and held to the caller's authorization depends on
  knowing which procedure it is, so such a call is never run unchecked. No
  ordinary client call reaches this refusal.
- **A termination whose query fails afterwards.** Neo4j logs no termination.
  DozerDB logs it, worded per release line: `outcome=FAILED
  reason=EFFECTS_POSSIBLE` at WARN on this line, `outcome=COMPLETED` at INFO
  on the calendar line. Why: each line states what it can observe of the
  command.
- **A wrong current password.** Neo4j 5.26 refuses `ALTER CURRENT USER SET
  PASSWORD` with a wrong current password and writes nothing to the security
  log. DozerDB writes one `AUTHORIZATION_DENIED` entry at ERROR with the user
  and reason `INVALID_CREDENTIALS`. A user who logged in through OIDC is
  refused the command, also with no entry in Neo4j; DozerDB writes one naming
  the user and the provider, reason `NOT_NATIVELY_AUTHENTICATED`. What the
  client receives is unchanged. Why: wrong current passwords from a logged-in
  session are password guessing, which needs evidence like a failed login, and
  a refused privileged command is evidence either way.
- **Changes with authentication disabled.** Neo4j's security log is written
  only with authentication enabled. DozerDB logs each such change attributed
  to `authentication-disabled` and warns at startup; what is not logged in
  this mode is listed under
  [Changes without an authenticated user](#changes-without-an-authenticated-user).
  Why: such a change can be made by any client that reaches a connector.
- **An initial password applied at a later start.** Neo4j notes it in
  `debug.log` only. DozerDB also logs it attributed to `local-bootstrap`.
  Why: it is a credential change of the administrator made outside every
  session.
- **Authentication, denial and policy entries are worded differently.** They
  carry DozerDB's own action names, reasons and the `dozerdb` extension; see
  the Partial classification under
  [Authentication and authorization denials](#authentication-and-authorization-denials).
- **Neo4j's own notices go to the security log, its user lookups nowhere.**
  Neo4j Community writes the initial user's creation and its DEBUG user
  lookups to `debug.log`. DozerDB writes the first to `security.log` at
  Neo4j's level and wording, and discards the lookups. Why: the first is a
  security event; the lookups repeat names an unauthenticated client chooses.
- **Logins and denials are written through a queue.** Neo4j writes every
  security-log line on the thread that raises it, before the client gets
  its answer. DozerDB queues login and denial events and writes one on the
  raising thread only when the queue is full. Every login and denial is
  logged, though a queued line is written shortly after the answer and is
  lost if the process is killed first
  (see [Authentication-event queue and health](#authentication-event-queue-and-health)).
  Why: a slow log should not delay ordinary logins.
- **Protocol logging omits contents.** Neo4j's internal Bolt protocol logging
  writes requests, replies and raw bytes in full. DozerDB logs their type,
  size and non-sensitive metadata only, because a request carries credentials
  and query text and a reply can repeat them: a syntax-error `FAILURE` quotes
  the failing statement with its password literal, and a `SUCCESS` can name a
  result column after a literal value.
- **A failure the client never read.** Neo4j attaches the undelivered failure
  to its `Unable to send error back to the client` warning as a suppressed
  exception with its message and stack trace. DozerDB writes the failure's
  status code, GQLSTATUS, fatal flag and the class names of its cause chain,
  and the type of the write failure. Why: for a syntax error the message
  repeats the failing statement, password literal included, and `debug.log`
  receives the warning at the default level.
- **Later entries that carry that failure.** Neo4j writes any later exception
  whose causes include the same write failure in full, statement included,
  for example the `Terminating connection due to network error` warning in
  `neo4j.log`. DozerDB writes such an entry with its message and the class
  names of its exception chain. An exception chain of more than 64
  exceptions, or one whose message cannot be read, is written the same way
  on every logger. Why: the connection keeps the write failure, with the
  undelivered failure attached, as the cause of its later write failures,
  and a chain that cannot be checked in full may hold it.
- **The Query API's internal Bolt client.** Neo4j writes the statement with
  its parameters, every record and the full failure message when that logger
  is at DEBUG. DozerDB writes the message type, the metadata key names of a
  `SUCCESS` and the code of a `FAILURE` only. After a fatal channel error,
  Neo4j also writes a hexadecimal dump of each reply the client ignores at
  WARN, and the client's decoding and encoding failures quote the reply or
  the request in their messages; DozerDB omits the dump and writes an entry
  carrying such a failure, or handing it over as a format argument, with the
  class names of its exception chain. The client's failures are recognised
  by an exception message containing `inbound message:` or
  `outbound message:`, or by a Netty `CodecException` (such as
  `DecoderException` or `EncoderException`) written by a logger under
  `org.neo4j.bolt.connection.` or with a stack frame, its own or a cause's,
  of a class under `org.neo4j.bolt.connection.` or
  `org.neo4j.server.queryapi.driver.`. The Bolt server's own codec failures
  keep their messages and stack traces, unless an exception message in their chain
  contains one of those two phrases. Why:
  statements carrying password literals and result values would be copied
  into `debug.log`, and hexadecimal is decoded trivially. This entry is also
  listed in
  [Client routes, imports and plugins](routes-imports-and-plugins.md#differences-from-neo4j).
- **Configuration change diagnostics omit the value.** Neo4j logs the new
  value of a setting changed at runtime. DozerDB logs the setting and the
  actor with `[value omitted]`, and its failure messages name the setting
  without the parser's or a listener's exception text.
