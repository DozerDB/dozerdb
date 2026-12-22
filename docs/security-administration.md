# Administration privileges

An installation upgraded from a release without enforced roles keeps the
access of its existing accounts by making each active one a member of `admin`,
and names them in a warning at every start until an operator reviews them.
Security records another edition left in the system database are ignored and
named, by kind and count, in a warning at every start. In the hardened profile
an installation needs an explicit, reviewed role assignment for every existing
account before it starts, and a policy with unreviewed kept accounts does not
start. See [upgrading an existing installation](security-migration.md).

Database admission, graph authority and administration are separate permissions.
`ACCESS` permits connecting to a database; it does not grant graph reads, writes,
schema changes or administration. PUBLIC initially grants home-database access.
Authenticated users can enter `system` for permitted commands, including their
own account inspection; this does not permit arbitrary reads or writes of the
system graph. Denied database access overrides an applicable grant.

Index and constraint creation, deletion and inspection each require their
corresponding privilege. Graph `WRITE` does not grant schema or name creation.
New node labels, relationship types and property names each have their own
creation privilege. A schema grant does not grant these name privileges.

DozerDB supports local database creation, deletion, start, stop, read-only/read-write
access mode and default Cypher language changes. Permission checks precede the
system change. A lifecycle command returns after its change has been carried
out, one database administration command at a time (see "Differences from
Neo4j"); `WAIT` is unsupported. `START` and `STOP` can target named, home or
all databases.
Cypher 25 supports database-scoped `SET DATABASE ACCESS` and
`SET DATABASE DEFAULT LANGUAGE`; Cypher 5 uses the DBMS-scoped forms.
A read-only database refuses writes even from an administrator. A configured
read-only restriction remains effective when the database command requests
read-write mode.

`SHOW SETTINGS` filters settings using the caller's `SHOW SETTING` grants and
denies, including name patterns. Inspection authority does not grant
`dbms.setConfigValue` authority.

`SHOW TRANSACTIONS` and `TERMINATE TRANSACTIONS` support database and username
scopes. Users can inspect and terminate their own transactions even without these
grants, including when an explicit transaction-management deny applies. Other
users' transactions require the matching permission; a deny wins over a grant.
An unauthorized termination reports `Transaction not found.` and leaves the
transaction running. This avoids revealing whether another user's transaction
exists. Termination requests cancellation; they do not undo an already committed
transaction.

## Which open work a policy change ends

A committed security policy change ends the open transactions and result
streams, in every database, of the users whose authority it can reduce, and
of nobody else:

| Change | Whose open work ends |
| --- | --- |
| A user's password, status, name, home database or auth provider link changes; the user is dropped | That user's. A user's own `ALTER CURRENT USER SET PASSWORD` ends that user's open work on every connection, and every connection of that user, the one that ran the command included, must log in again with the new password; it ends no other user's work. |
| `GRANT ROLE` or `REVOKE ROLE` | The user who gains or loses the role. A granted role can carry denies, so a grant counts. Other holders of the role are not concerned. |
| `GRANT`, `DENY` or `REVOKE` of a privilege on a role; `RENAME ROLE`; `DROP ROLE` | Every user who holds the role, natively or through a provider's group mapping. A change to `PUBLIC` therefore ends everyone's open work. |
| `CREATE USER` (without an auth provider link); `CREATE ROLE` | Nobody's, with one exception: users of an external provider whose groups map to the new role's name. |
| An auth provider link is added, changed or removed | The linked user's, and that of every user admitted through an external provider. |
| A change made by code inside the server (a plugin writing to the system database) | Everyone's. |

An ended transaction can be cancelled; open a fresh transaction before
retrying. Regranting a role or reactivating an account does not restore an
ended transaction. Open work that a change does not concern continues and
commits as if the change had not happened. Every new transaction, of any
user, is authorized against the current policy.

While a policy change is being committed, a short interval, the new
transactions, commits and result records of the users it concerns (the same
users as in the table) are refused with a transient error instead of using
the earlier policy, and the client retries. Everyone else's work starts,
commits and streams during that interval as at any other time; see "Ordering
with policy changes".

Once a transaction's authorization has ended (a policy change concerned its
user, its account was suspended or its deadline passed), its client receives
nothing more from it:

- After such a policy change or a suspension the server ends the transaction: its
  next statement or its commit fails with
  `Neo.ClientError.Security.AuthorizationExpired`, and nothing it wrote is
  kept. A transaction past its deadline is ended by its timeout, as in Neo4j.
- A result being streamed releases no record produced after the end; the
  stream fails with `Neo.ClientError.Security.Unauthorized`. Records released
  before the end are not retracted.
- Inside the server, every new kernel read, every new scan and every request
  for the transaction's access mode is refused as unauthorized.

A commit that already holds its final permission, or a protected action
already in progress, may finish. On the calendar line a scan that was already
open when the authorization ended may still yield further rows to code
running inside the server, such as a procedure, because the kernel fixes a
scan's access mode when the scan begins. Those rows reach no client, and the
transaction can neither write nor commit after the end.

## Keeping an administrator

DozerDB refuses a policy change that would leave no **active native
administrator**: a user that is not suspended, has a native password and may
both grant and revoke privileges (`ASSIGN PRIVILEGE` and `REMOVE PRIVILEGE`
on the DBMS, granted and not denied through any of its roles or `PUBLIC`).
Such a user can restore every other right, its own included, so while one
remains nobody is locked out of security administration.

The check runs when the change commits, whatever statement makes it:

- `DROP ROLE` of the role that carries the rights, such as `admin`;
- `REVOKE` of those rights from the role, or a `DENY` of them to any role the
  last administrator holds, `PUBLIC` included;
- `REVOKE ROLE` from the last administrator;
- `ALTER USER ... SET STATUS SUSPENDED` or `DROP USER` of the last
  administrator, or removing its native password;
- `CREATE OR REPLACE USER` of the last administrator, or `CREATE OR REPLACE
  ROLE` of the role that carries the rights, since each replaces the account
  or role with one that does not administer;
- any of these by another user who holds user or role management.

Concurrent changes cannot both take effect: when two administrators each
remove the other at the same moment, one change succeeds and the other fails,
because the first change ends its transaction; retried, it is refused by the
check above.

The statement fails with `Neo.ClientError.Statement.ArgumentError` and the
message "This change is refused because it would leave no active native
administrator ...", and nothing is changed. The attempt is written to the
[security log](security-audit.md#privileged-actions-and-refusals) with
the user who made it, the attempted actions and the reason
`LAST_ADMINISTRATOR`. Give another active native user the rights first, then
repeat the change. Bolt
and the Query API return that message; the deprecated HTTP transactional
endpoint returns the same code with Neo4j's general "Failed to commit
transaction" message, as it does for every refusal at commit.

What the check leaves alone:

- a change after which an administrator remains, including renaming the
  administrator or its role, and a restriction the administrator can lift
  again (for example `DENY ROLE MANAGEMENT ON DBMS TO admin`);
- a policy that already has no such administrator: its changes are not
  refused, so they cannot be blocked by a state they did not cause;
- an installation whose `dbms.security.authentication_providers` does not
  include `native`: no native user can sign in there, so there is no native
  administrator to keep;
- changes made with `dbms.security.auth_enabled=false`, the recovery route
  described below.

External identities do not count: their roles come from the identity
provider at each login and are not stored. An installation that is
administered through an identity provider and keeps `native` among its
authentication providers therefore needs one active native administrator, as
a way back in when the identity provider is unavailable.

## Administration with authentication disabled

With `dbms.security.auth_enabled=false` every client has full access without
logging in, and startup writes a warning that says so to `neo4j.log`,
`debug.log` and `security.log`. As in Neo4j, this is the way to recover an
installation whose administrator password or role was lost: restart with
authentication disabled on a host only you can reach, repair the account
(`ALTER USER`, `CREATE ROLE`, `GRANT`), and restart with authentication
enabled. Every such change to users, roles and privileges is written to the
[security log](security-audit.md#changes-without-an-authenticated-user),
attributed to `authentication-disabled`. The hardened profile refuses to
start with authentication disabled.

An installation that has never run with authentication enabled has no
security policy. Role and privilege commands (`CREATE ROLE`, `GRANT`, `DENY`,
`REVOKE`, `SHOW ROLES`, `SHOW PRIVILEGES`) then fail with
`Neo.ClientError.Statement.ArgumentError` and a message that names
`dbms.security.auth_enabled`; user commands work. Enable authentication to
create the policy (see
[upgrading an existing installation](security-migration.md) when it already
has users).

## Ordering with policy changes

Admission, final commit permission and protected-action entry are ordered with
policy publication. An action permitted before publication may finish after the
policy change is acknowledged. Publication does not wait for earlier storage or
other permitted effects to finish. A stale context cannot obtain a later
permission. While a policy transition is pending, new admission and new
permissions of the users it concerns refuse, with a transient error, rather
than use the earlier policy; a user the change does not concern has the same
authority before and after it, and is admitted. During that interval the
server does not read the policy it is changing, so it also refuses, to be
retried:

- every user, when the change is one that ends everyone's open work (a
  privilege of `PUBLIC`, or a change made by code inside the server);
- a user it has not authorized since it started, or whose authority an
  earlier change altered since it last authorized that user, because it
  cannot tell yet whether the pending change concerns that user;
- a user of an external provider who is linked to a local user. An external
  user without such a link waits for the change to commit instead.

A login with well-formed credentials that does not succeed in that interval
fails with `Neo.TransientError.Security.AuthProviderFailed` and is written to
the security log as `TRUST_FAILURE` with reason `PROVIDER_UNAVAILABLE`, whatever
the user name and whether or not the password was right, so that the answer
does not tell which user names exist; the client retries. A malformed
authentication token keeps the client error it gets outside the interval.

A transaction that changes the policy itself commits only if no other policy
change is pending or was committed since it began; otherwise it fails with a
transient error and can be retried. The server remembers what the last 4096
policy changes concerned: a security context that server-side code kept and
left unused across more changes than that is refused.

A policy change whose commit fails before anything is appended to the
transaction log is given up: that one statement fails with
`CANCELLED_BEFORE_EFFECT`, nobody else is affected, and the statement can be
sent again once the cause is removed. This is the case when the server cannot
reserve store space for the commit (Neo4j's out-of-disk-space protection, where
it is switched on), as in Neo4j, where such a failure fails only that
transaction.

A policy commit that fails after its append to the transaction log began is
uncertain: the log may or may not hold the change. Its statement fails with
`UNCERTAIN`, and from then on every login, every new transaction, every commit
and every result is refused with a transient error, for every user, until the
server is restarted. The server does not guess which policy is in force. To
recover, remove the cause (the server log names it; typically the disk that
holds the transaction logs is full or failing), restart the server, and read
the policy (`SHOW ROLES`, `SHOW USERS`, `SHOW PRIVILEGES`) before deciding
whether to send the change again: the restart recovers the system database
from its transaction log, so the change is either fully there or absent.
Neo4j treats a failed log append or store update as a database panic, which
also needs a restart.

An error or cancellation does not establish that nothing changed. Outcome
messages distinguish `CANCELLED_BEFORE_EFFECT` for a commit that did not begin
its append to the transaction log and has no recorded independent effect,
`COMMITTED_BUT_UNACKNOWLEDGED` for a completed transaction or independent action
whose enclosing acknowledgment failed, and `UNCERTAIN` when effects may have
occurred without a completion receipt. Some embedded API wrappers retain the
category in their structured cause rather than their top-level text. Inspect
actual state before retrying an uncertain action.

A commit that a constraint of the database refuses, or that deletes a node with
relationships, is reported as Neo4j reports it:
`Neo.ClientError.Schema.ConstraintValidationFailed` with Neo4j's message. This
holds too when the transaction used a label, relationship type or property name
for the first time (the name stays, as in Neo4j) and for one batch of
`CALL ... IN TRANSACTIONS`, so `ON ERROR CONTINUE` goes on to the next batch.
After a procedure that administers the server, the effect of the procedure
stays and the message says so: it begins with `COMMITTED_BUT_UNACKNOWLEDGED`, or
with `UNCERTAIN` while the procedure was still running elsewhere in the request.
The status of a batch then has only the general text "A constraint imposed by
the database was violated."
`ON ERROR RETRY` does not repeat a batch whose commit was refused after such a
procedure. An error before the commit, for example a deadlock, is retried as in
Neo4j and calls the procedure again.

`START DATABASE`, `STOP DATABASE`, `DROP DATABASE` and
`CREATE OR REPLACE DATABASE` act on the database only after their system
transaction has committed. A command that is refused, for example because the
administrator's role was revoked while it ran, or whose commit fails, starts,
stops, drops and replaces nothing: the database stays as `SHOW DATABASES`
reports it. A successful command still returns only when the database has been
started, stopped, dropped or replaced; a replaced database is dropped first and
its successor is created and started after the old files have been deleted. If
that step itself fails after the commit, the command reports the failure and
`SHOW DATABASES` shows the requested state. After a failed start or stop,
check the database before repeating the command. A failed drop or replacement
is completed by the server, as described next.

`CREATE DATABASE`, `CREATE OR REPLACE DATABASE`, `DROP DATABASE`,
`START DATABASE`, `STOP DATABASE` and `ALTER DATABASE ... SET ACCESS` run one
at a time. A command issued while another one runs waits until that one has
finished, including the start, stop or deletion it carries out, and then acts
on what it left: `CREATE DATABASE ... IF NOT EXISTS` of a name created in the
meantime and `DROP DATABASE ... IF EXISTS` of a database dropped in the
meantime do nothing. `SHOW DATABASES` does not wait. An explicit transaction
on the `system` database that has run one of these commands holds the others
back until it commits or rolls back, so finish such a transaction promptly.
The wait has no limit by default: `db.lock.acquisition.timeout` limits how
long a command waits for the one before it, and `db.transaction.timeout`
ends a transaction that is left open.

`CREATE DATABASE` of a name that is taken fails with
`Neo.ClientError.Database.ExistingDatabaseFound`. `START DATABASE`,
`STOP DATABASE`, `ALTER DATABASE` and `DROP DATABASE` of a database that does
not exist, or that a concurrent `DROP DATABASE` removed first, fail with
`Neo.ClientError.Database.DatabaseNotFound`; with `IF EXISTS`, `ALTER DATABASE`
and `DROP DATABASE` do nothing instead.
`CREATE OR REPLACE DATABASE` of a name that does not exist creates the
database, as in Neo4j.

`DROP DATABASE` and `CREATE OR REPLACE DATABASE` delete the old database's
files only after the command has committed. The command's transaction also
records, in the system database, that the files are still to be deleted; the
record is closed when they are gone. If the server stops before the files are
deleted, or their deletion fails, they remain on disk and the record stays
open. The files of a dropped database are never opened again under its name:

- While a record is open, no database is opened under that name.
- At the next start, and before the next `CREATE DATABASE` of that name, the
  server first deletes the dropped database's store, transaction logs and
  scripts directories and closes the record. The database created or replaced
  under the name then starts empty.
- If the files still cannot be deleted, the name stays closed. `CREATE
  DATABASE` of that name fails and commits nothing. A replacement that is
  already listed is not started, and its queries fail. If the name is the
  default database's (after `initial.dbms.default_database` was changed to
  it), the server does not start. Remove the cause, for example file
  permissions, then repeat the command or restart the server.
- Symbolic links are handled much as in Neo4j, except where following one
  would delete files that are not the dropped database's alone:
  - A transaction-log (`data/transactions/<name>`) or scripts directory
    that is a link is removed as a link; what it points to is kept. A
    dangling link is removed too.
  - A store directory (`data/databases/<name>`) that is a link to a
    directory of the database's own, outside the Neo4j home and every
    server directory listed below, is deleted where it points, together
    with the link, because the store directory resolves to where the link
    points. This holds also when the link was made after the database was
    opened.
  - A store directory that is a link anywhere else is refused: to a
    directory that is, holds or lies in the Neo4j home, the data directory
    (anything in it other than the database's own store directory, such as
    another database's directory, `data/transactions`, `data/dbms` or a
    dump), or another database's store or transaction-log directory.
    The same protection covers every directory and file that a setting
    names as a path, whichever of Neo4j, DozerDB or a plugin declares the
    setting. The server reads these settings from its configuration, so a
    path setting that a later version or a plugin adds is covered without
    being listed here. They include the configured databases,
    transaction-log, scripts, dumps, logs, plugins, import and licenses
    directories, configuration (`server.directories.configuration`), seeds
    (`server.directories.seeds`), libraries (`server.directories.lib`),
    runtime state (`server.directories.run`) and the auth store
    (`internal.server.directories.auth`). They also include Windows service
    tools, initialization scripts, import work and composite query profile
    output, and the metrics directory when the metrics plugin is installed.
  - A file that a setting names is kept with the directory that holds it: a
    store directory linked to that directory, or to one above it, is
    refused. This covers each OIDC provider's CA bundle
    (`dbms.security.oidc.<provider>.ca_bundle`), the Bolt Unix socket
    (`server.bolt.unix_socket_path`), the PID file, the logging
    configuration files and the system initialization file, including the
    targets of file links. A store directory of the database's own that does not
    hold the file is still deleted.
  - TLS protection covers the home's certificates directory and each
    configured policy's base, trusted-certificate, revocation-list and
    private-key directories and its certificate and key files, including
    policies currently disabled.
  - One kind of path is treated more narrowly: a setting left at a built-in
    default that is an absolute path names a directory the server shares
    with other programs, such as the system temporary directory that cloud
    storage transfers use. A store directory linked to that directory, or to
    one that holds it, is refused, and a database's own store directory
    inside it is still deleted. Once the setting is configured, its
    directory is protected like any other.
  - The server checks before the drop commits and again before deletion,
    including each retry. It resolves configured paths at each check. A
    refusal before commit keeps the database. A refusal after commit keeps
    the files and leaves the name closed. To complete the drop, either
    replace the link with the directory it stands for
    and restart the server, which then deletes that directory, or move both
    the link and the database's transaction-log directory out of
    `data/databases` and `data/transactions` and restart, which closes the
    record and deletes nothing.
  - Each link removed or followed is written to `security.log` with the
    path it pointed to. A linked `data`, `data/databases` or
    `data/transactions` directory is resolved as usual and is not affected.
- Each such step is written to `security.log`; see
  [dropped databases](security-audit.md#dropped-databases).

Do not put files into the directories of a dropped database while its
deletion is open: they are deleted with it. A store directory that no open
record names is opened by `CREATE DATABASE` as before, so a database can
still be created over files loaded with `neo4j-admin database load`. Records
of databases dropped by an earlier release say nothing about files and are
never acted on: a database created under such a name since then keeps its
store.

`DROP DATABASE <name> DUMP DATA` writes a dump of the database before its
files are deleted; `DROP DATABASE <name>` and `DROP DATABASE <name> DESTROY
DATA` write none, and neither does `CREATE OR REPLACE DATABASE`.

- The dump holds the database's store and transaction logs in the archive
  format of `neo4j-admin database dump`, and `neo4j-admin database load`
  reads it.
- It is written under the dumps directory (`server.directories.dumps.root`,
  by default `data/dumps`), in a directory of its own for each drop:
  `<name>-<time of the drop in UTC>-<identifier>/<name>.dump`, for example
  `data/dumps/sales-20261120T101500Z-3f2a9c1e/sales.dump`. A later drop of
  the same name never replaces an earlier dump. To load one, pass that
  directory as `--from-path`.
- Before the command commits, the server creates the dumps directory if it is
  missing and checks that it is a writable directory with at least as much
  free space as the database's store and transaction logs take. If it is not,
  the command fails, nothing changes and the database keeps running. The
  command is refused the same way when the database's transaction-log
  directory is a symbolic link, or its store directory is one that a drop
  refuses; see below. The space check is an estimate: the archive is
  compressed and usually smaller, and space that runs out between the check
  and the dump still fails the dump after the commit, as described below.
- After the commit the database is stopped, the dump is written, and only
  then are the files deleted. The archive gets its name when it is complete,
  so a `<name>.dump` file is always a whole dump, and on Linux and macOS the
  name and its directory are forced to disk before any file is deleted. A dump that fails
  while it is written leaves no partial file behind.
- A dump takes about as long as `neo4j-admin database dump` of the same
  database. While it is written no other database is created or dropped, and
  a dump still owed at startup is written before the other databases are
  opened, so a large one delays the server's start by that time.
- If the dump cannot be written after the commit, for example because the
  disk is full, the command reports the failure and deletes nothing. The
  database is no longer listed, its files stay on disk, and its name stays
  closed as described above. At the next start, and before the next `CREATE
  DATABASE` of that name, the server writes the dump first and deletes the
  files only when it exists.
- A store that was not closed cleanly, for example because the server was
  killed between the commit and the stop, is not dumped, as `neo4j-admin
  database dump` does not dump one; its files are kept and the name stays
  closed. To free the name, move both of the database's directories out of
  `data/databases` and `data/transactions`: they are the data, and can be
  opened under another name with `CREATE DATABASE`. The server then closes
  the record without a dump. While the transaction-log directory is still
  there, even with the store directory gone, the server keeps it and the name
  stays closed.
- A database whose transaction-log directory is a symbolic link is not dumped:
  the dump writer, like `neo4j-admin database dump`, does not follow the link.
  A store directory linked to a directory of the database's own outside the
  home and the server's directories is dumped from there, then deleted as
  described above; one that a drop refuses is neither dumped nor deleted.
  Before the command commits, the server refuses both cases: the command
  fails, nothing changes and the database is kept. A directory replaced by
  such a link after the commit fails the dump as described above; every file
  is kept and the name stays closed. To complete the drop, replace the link
  with the directory it stands for and restart the server, which then writes
  the dump and deletes the files; or move both the link and the database's
  other directory out of `data/databases` and `data/transactions` and restart,
  which closes the record without a dump.
- `DROP DATABASE <name> IF EXISTS DUMP DATA` does nothing when the database
  does not exist. DozerDB has no composite databases and no aliases; `DROP
  COMPOSITE DATABASE ... DUMP DATA` and `CASCADE ALIASES DUMP DATA` never
  delete a database's files without the dump either.
- Each dump is written to `security.log`; see
  [dropped databases](security-audit.md#dropped-databases).

A dump is the whole database in one file, and the privileges of the dropped
database no longer protect it: whoever can read the dumps directory can read
the data. On Linux and macOS the server creates each drop's directory readable
only by the user the server runs as (`0700`) and the archive readable and
writable only by that user (`0600`), and creates the dumps directory itself
the same way (`0700`) when it is missing; an existing dumps directory keeps its
permissions. On Windows the files take the directory's permissions. Keep that
directory as protected as the data directory, and remove dumps you no longer
need; the server never deletes one.

The records cover dropped names only. A database that is listed opens
whatever store is under its name, as in Neo4j: after a system database is
restored from a backup, or a store is loaded under a listed name, check that
each database holds the store you expect before granting access to it.

An earlier DozerDB release does not read these records. If it runs on a
system database with an open record, a database it creates under that name
opens or writes the store the record names, and when this release or a later
one starts again it deletes that store first. Before you start an earlier
release, make sure that no record is open: every `DROP DATABASE` and `CREATE
OR REPLACE DATABASE` returned successfully, and `security.log` has no
`DROPPED_STORE_DELETION` entry with `outcome=FAILED` that a later
`outcome=COMPLETED` for the same database does not follow.

`DROP DATABASE` and `CREATE OR REPLACE DATABASE` are refused for the default
database (`initial.dbms.default_database`) with
`Neo.ClientError.Statement.ArgumentError`; nothing changes. `system` cannot be
dropped or replaced either.

Database names are case-insensitive and stored in lower case, and so is the
default database's: with `initial.dbms.default_database=Movies` the default
database is `movies`. `SHOW DATABASES` lists it once, as `movies`, with
`default` and (for a user without a home database of their own) `home` set to
`true`; `SHOW DEFAULT DATABASE` and `SHOW HOME DATABASE` return it; privileges
granted on the home database or home graph apply to it; and the refusals above
apply to either spelling.

Automatic label, property-key and relationship-type name creation can commit
independently of the enclosing graph transaction. Such names may remain after
that transaction fails. Their creation receives its own current permission;
an earlier permission may finish after publication, while a later one refuses.
An enclosing failure preserves known or possible independent effects instead
of claiming that cancellation undid them.

Nested and replacement transactions retain the initiating identity and immutable
policy, recheck database access, and cannot extend the original transaction's
configured timeout: the bound is checked at each of their operations, and their
own timeout is shortened to what is left. Workers retain that same bound. Native passwords do not have
a credential expiration time. Cancellation requests do not establish whether a
commit completed, undo durable changes, recall delivered data or guarantee a fixed
stop time.

On the calendar line, requesting the parallel Cypher runtime falls back to the
slotted runtime. Check PROFILE's reported runtime when diagnosing query execution.
Installed JVM extensions remain trusted operator code; installation and version
checks alone do not establish their background job authorization behavior.

Composite, replica, remote-alias, local-alias management and server-management
commands are unsupported. DozerDB does not provide CDC transaction-log enrichment:
`SET OPTION txLogEnrichment`, `REMOVE OPTION txLogEnrichment` and creation options
requesting it are explicitly rejected. No standalone database-option privilege is
advertised. `ALTER DATABASE` remains useful for access-mode and default-language
changes. CDC is follow-on functionality; storing an option alone would not enable
change capture.

## Password resets

`ALTER USER name SET PASSWORD 'password'` without a `CHANGE` clause keeps the
user's stored "password change required" flag, as in Neo4j: resetting the
password of a user created with `CHANGE NOT REQUIRED` does not make that user
choose a new one. Add `CHANGE REQUIRED` to require it.

In the hardened profile (`dbms.security.hardened=true`) the same command sets
the flag when the password is another user's: the user must change the
password at the next login, as after `CREATE USER`. An explicit
`CHANGE NOT REQUIRED` is obeyed, for accounts such as service users that
cannot change a password interactively. The rule does not apply when users
set their own password with `ALTER USER` or with
`ALTER CURRENT USER SET PASSWORD`, nor to a command that sets no password.

## Differences from Neo4j

- **A dropped database's files are never opened under its name again.** Neo4j
  Community has no `DROP DATABASE` and never compares the store identifier it
  records for a database (`store_random_id`) with the store on disk; the Neo4j
  Operations Manual 2026.11 (*Create databases*) says that `CREATE DATABASE`
  mounts store files already present under the name. DozerDB records every
  drop's pending file deletion in the system database, completes it at
  startup and before the name is reused, and keeps the name closed while the
  files cannot be deleted; see "Ordering with policy changes". Why: privileges
  are granted by database name, so a database created over a dropped
  database's files would give its users the dropped data. Neo4j removes a
  linked transaction-log directory as a link and deletes a linked store
  directory where it points; DozerDB does the same, with three differences.
  A store directory linked into the Neo4j home, the data directory or another
  of the server's directories (those listed under "Ordering with policy
  changes", the metrics directory among them), or to another database's store
  or transaction logs, is refused, before the commit when the link is already
  there, and nothing is deleted. Why: Neo4j's layout resolves a linked store
  directory to where it points, so a deletion that followed it there would
  delete another database's files or the server's. When the link was made
  after the database was opened, Neo4j's own drop removes only the link;
  DozerDB also deletes the directory it points to, as a drop after a restart
  does in both. Why: the outcome of a drop does not depend on when the server
  last opened the database. A dangling link at a dropped database's
  directory, which Neo4j leaves, is removed. Why: it would otherwise stand
  where a database created later under the name puts its directory.
- **`DROP DATABASE ... DUMP DATA` deletes nothing until its dump exists, and
  the dump's file layout is DozerDB's own.** The Neo4j Operations Manual
  2026.11 (*Delete databases*) documents the clause for Enterprise Edition:
  the dump is stored in the directory that `server.directories.dumps.root`
  names and is equivalent to one produced by `neo4j-admin database dump`. It
  does not give the file's name, and does not say what happens when the dump
  cannot be written. Neo4j Community parses the clause and has no `DROP
  DATABASE`. DozerDB writes the dump with Community's own dump writer to
  `<name>-<time>-<identifier>/<name>.dump` under that directory, owner-only
  on Linux and macOS, refuses the command before it commits when the
  directory cannot be used or has less free space than the database's files
  take, and keeps the files and the name closed while a dump is still owed;
  see "Ordering with policy changes". Why: the clause asks for the data to be
  kept, so a drop that cannot keep it must not delete it, a directory per
  drop means no dump is ever replaced, and a dump is the whole database, so
  only the server's own user may read it.
- **Database lifecycle commands return when they are done.** The Neo4j
  Operations Manual 2026.11 (*WAIT options*) says that database management
  commands default to `NOWAIT`: they return at once and the change is carried
  out in the background after the commit. DozerDB creates and starts, starts,
  stops or drops the database before `CREATE`, `START`, `STOP` or `DROP
  DATABASE` returns, and runs these commands one at a time (see "Ordering with
  policy changes"). A `DROP DATABASE` of a database on which a client holds a
  transaction open therefore returns only after the database's stop, which
  waits for that transaction as a Neo4j database stop does: up to
  `db.shutdown_transaction_end_timeout` (10 s by default), then up to a
  minute more for the terminated transaction to end. Why: when a command
  returns, its change has taken effect, and the next command starts from that
  state.
- **The default database cannot be dropped or replaced.** Neo4j's planner
  refuses `DROP DATABASE` only for `system`, and the Neo4j Operations Manual
  2026.11 (*Delete databases*) names no restriction for the default database.
  DozerDB refuses `DROP DATABASE` and `CREATE OR REPLACE DATABASE` for it.
  Why: DozerDB starts and stops the default database with the server, apart
  from the databases that commands create, so a drop would remove it from
  `SHOW DATABASES` while its store kept running. To replace its content,
  point `initial.dbms.default_database` at another database and drop the old
  one.
- **A default database name written in mixed case is still the default
  database.** Neo4j Community hands the value of
  `initial.dbms.default_database` on as it is written, while database names
  are stored in lower case; its `SHOW DATABASES` compares the two exactly, so
  with a setting such as `Movies` it reports `default` and `home` as `false`
  for `movies` and `SHOW DEFAULT DATABASE` returns no row. DozerDB uses the
  lower-case name throughout. Why, for the listing: `movies` is the default
  database, so it is listed as the default; the Neo4j Operations Manual
  2026.11 (*Naming rules for databases*) states that database names are
  case-insensitive and normalized to lower case. Why, for privileges:
  privileges on the home database and the home graph apply to `movies` for
  every user without a home database of their own, so the name as written
  would deny those users the access `PUBLIC` grants.
- **An upgrade keeps existing accounts' access.** On an installation with
  users but no roles, Neo4j gives `admin` to one default administrator
  (`neo4j-admin dbms set-default-admin`) and `PUBLIC` to everyone else.
  DozerDB makes every existing active account a member of `admin` and warns
  about each until it is reviewed, also on a store that holds security
  records from another edition, which it ignores and names at every start; the
  hardened profile requires a reviewed plan instead and does not start while
  a kept account is unreviewed. Why: earlier DozerDB releases gave every
  authenticated user unrestricted access, so Neo4j's rule would break existing
  application accounts. See
  [upgrading an existing installation](security-migration.md#differences-from-neo4j).
- **`SHOW USERS` and `SHOW CURRENT USER` return roles, suspension and home
  database.** Neo4j Community Edition returns `null` in the `roles`,
  `suspended` and `home` columns, and so did DozerDB releases before 2.0.0.
  DozerDB now returns the account's roles (with `PUBLIC`), whether it is
  suspended, and its home database, as Neo4j Enterprise Edition does. With
  authentication disabled no role policy exists and `roles` holds `PUBLIC`
  only. Why: an administrator must be able to see who holds which role and
  which accounts are suspended. A client that relied on `null` in these
  columns sees values after the upgrade.
- **A policy change ends the open work of the users it concerns.** In Neo4j
  Community a connection keeps the authority it logged in with: a password
  change, a suspension or `DROP USER` does not end it. The Neo4j Operations
  Manual 2026.11 (*Manage users*) states that deleting a user does not end
  that user's connections, sessions, transactions or queries, and says
  nothing about a user's open sessions after a password change. DozerDB ends
  the open transactions and result streams of the users a change concerns,
  and leaves everyone else's running. After a password change every
  connection of that user must log in again; see "Which open work a policy
  change ends". Why: a revoked role, a suspended account or a replaced
  password must stop work that was started with it, and a password is often
  changed because it leaked.
- **A policy change that is committing briefly refuses the users it
  concerns.** In Neo4j Community a login's authority is fixed when the
  connection logs in, so no transaction is ever refused because a user, role
  or privilege change is being committed. In DozerDB, for the short interval
  in which such a change commits, the users it concerns cannot start or
  commit a transaction or receive further result records: they get a
  transient error and retry, and other users are not affected; see "Ordering
  with policy changes" for the cases in which a user the change does not
  concern is asked to retry as well. Why: work admitted during that interval
  would otherwise run with authority the committing change takes away.
- **A refused native login hashes a password whatever its name.** Neo4j Community
  hashes the password a client sends only when the user name is a user with a
  native password. A name that is no user, and a user that only an external
  provider authenticates, are refused without that work, so the refusal comes
  sooner. DozerDB then checks the password against a stored credential that
  belongs to no user, made when the server starts: each of these refusals
  does the password-hashing work of a wrong password for an existing user.
  A locked user is the exception: Neo4j's lockout answers before it hashes,
  so a locked user with a native password costs no hash, while a locked user
  without one still costs the check described here.
  The error, the HTTP status and the `security.log` entry are unchanged. Why:
  how long a refusal takes should not show which user names have a password.
  This does not hide which user names exist. As in Neo4j, only an existing
  user is locked after `dbms.security.auth_max_failed_attempts` failed
  logins, and then gets `Neo.ClientError.Security.AuthenticationRateLimit`
  (HTTP status 429) until `dbms.security.auth_lock_time` has passed; a name
  that is no user never gets that answer. Only the hashing work is made
  equal, not everything a login does.
- **A password reset requires a change in the hardened profile.** Neo4j keeps
  the stored flag when `ALTER USER ... SET PASSWORD` has no `CHANGE` clause.
  In the hardened profile DozerDB requires the user to change a password that
  someone else set, unless the command says `CHANGE NOT REQUIRED`; see
  "Password resets". Why: after a reset the administrator knows the user's
  password, and `CREATE USER` already requires a change by default. By
  default DozerDB behaves as Neo4j does.
- **The last administrator cannot be removed.** Neo4j does not prevent these
  changes; its Operations Manual 2026.11 (*Recover admin user and password*)
  describes recovering a lost administrator or `admin` role by restarting
  with authentication disabled. DozerDB refuses the change with
  `Neo.ClientError.Statement.ArgumentError`. Why: the result is a server that
  nobody can administer, and in the hardened profile, which refuses
  authentication disabled, there is no way back.
- **A refused attempt to remove the last administrator is logged.** Neo4j
  has no such refusal and so no entry for one. DozerDB writes a `security.log`
  entry for each attempt the check refuses (who tried, the attempted actions,
  the reason `LAST_ADMINISTRATOR`, no credential), after the entry of the
  command itself. Why: an attempt by another user to remove the last
  administrator is a security event the next administrator must be able to
  see, even though nothing changed.
- **Role administration on an installation without a policy.** Neo4j
  Enterprise administers roles with authentication disabled on any
  installation. DozerDB does so only when the installation has run with
  authentication enabled before, because that is when its policy is created;
  otherwise role and privilege commands fail with
  `Neo.ClientError.Statement.ArgumentError`, naming
  `dbms.security.auth_enabled`. Why: without a policy there is nothing the
  roles could apply to, and creating one silently would skip the reviewed
  role assignment of existing users.
- **Changes with authentication disabled are logged.** Neo4j writes its
  security log only with authentication enabled. DozerDB writes each to
  `security.log` attributed to `authentication-disabled` and warns at startup. Why:
  with authentication disabled any client can rewrite the policy, and the
  next administrator must be able to see that it happened.
- **`dbms.security.auth_cache_ttl`, `dbms.security.auth_cache_use_ttl`,
  `dbms.security.auth_cache_max_capacity`.** Neo4j Enterprise uses them to
  tune its authentication cache. DozerDB has no authentication cache and
  refuses to start when one of them is set, with an error that names the
  setting and says so; with strict configuration validation turned off
  (`server.config.strict_validation.enabled=false`) it logs that warning and
  ignores the setting. Why: accepting a cache setting silently would suggest
  a behaviour that does not exist. Remove them from a configuration migrated
  from Neo4j.
- **`internal.cypher.security_aware_planner_ast_predicate_inserter_enabled`
  (calendar line).** Neo4j 2026.11 added this internal setting, off by
  default. When it is on, Neo4j's planner adds label and relationship type
  conditions to read queries, derived from the user's traverse privileges, so
  it can choose narrower scans; the privilege checks during the query stay as
  they are. DozerDB does not supply those privilege details to the planner
  yet: with the setting on, a user without full traverse would get no rows,
  and checks such as `NOT EXISTS { ... }`, `count { ... } = 0` or `OPTIONAL
  MATCH` would give the opposite answer. DozerDB therefore starts, turns the
  setting off and logs a warning in `neo4j.log` and `debug.log` that it is not
  implemented yet and is ignored. Query results are those with the setting
  off. Remove the setting to silence the warning. Support is planned for a
  later release. In Neo4j Community the setting changes no result either,
  because every user has full access. The setting is internal, so `SHOW
  SETTINGS` does not list it.
- **Native authorization takes effect at commit.** DozerDB reuses a native
  user's roles and privileges until a change affects them. A committed
  revocation, denial or suspension applies to the next transaction, including
  on an existing connection. There is no expiry interval or manual flush.
  Each server keeps up to 8,192 native identities in memory. Eviction and
  restart require fresh reads. Authentication and OIDC authorization are
  separate and do not use this cache.
  In a mixed Bolt workload on eight CPUs shared with the clients, native
  security handled 0.9% fewer requests per second with one client and
  3.9% fewer with sixteen than with authentication disabled. The single-client
  difference was within measurement uncertainty. HTTP requests authenticate
  individually, so the Bolt results do not predict HTTP throughput.
- **An ended authorization stops at its next step.** Once a transaction's
  authorization has ended, DozerDB refuses its next kernel read, new scan,
  request for its access mode and result record, instead of at its next
  checked operation; see the start of this page for what a client observes.
  On the calendar line a scan already open inside the server may still yield
  rows to server-side code such as a procedure; they reach no client. Why: so
  that no client receives an answer after a revocation.

The compatibility reference is Operations Manual 2026.11, *Database privileges*,
*Alter databases*, and *Transaction management privileges*. Diagnostic wording is
DozerDB behavior and may differ from Neo4j Enterprise.
