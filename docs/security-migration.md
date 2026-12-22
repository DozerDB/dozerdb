# Upgrading an existing installation to enforced roles

Earlier DozerDB releases gave every authenticated native user unrestricted
access. With authentication enabled, this release enforces roles and
privileges. An upgrade with an unchanged configuration keeps what every
existing account could do, tells you which accounts those are at every start,
and lets you narrow their access when you are ready. In the hardened profile
(`dbms.security.hardened=true`) nothing is kept by default: the server does
not start until an operator has decided what each existing account may do.

A new installation is different: it starts with the default `neo4j`
administrator, which must change its initial password, and needs no migration.

## Back up before the first start of the new release

Take an offline backup of the system database before the first start of this
release: stop the server, back up the system database, keep the backup, and
only then start the new release for the first time. In the hardened profile,
and before applying a plan, treat this as a required step.

The backup is the only safe way back. DozerDB releases from before enforced
roles do not know the converted security policy: started on a converted system
database, such a release would give every authenticated user unrestricted
access again, whatever you narrowed since. Those releases cannot be changed to
refuse it, so going back means restoring this backup, never starting an earlier
release on the converted store (see "Downgrades" below).

The backup must come before the first start: that start converts the security
policy in the default profile, and in either profile it also runs Neo4j's own
system database upgrade when the release moves to a newer Neo4j version.

## Default: existing accounts keep their access

When the upgraded server first starts on a system database that has users but
no roles, with authentication enabled, it creates the built-in roles and makes
every existing active account with a native password a member of the built-in
`admin` role. That is the access the earlier release gave it: reads, writes
and administration work as before, over Bolt and HTTP, with no configuration
change.

- **Suspended accounts stay suspended** and receive no role. An administrator
  who reactivates one later decides its roles; until then it has `PUBLIC` only.
  Releases before 2.0.0 did not enforce a suspension, so check the accounts
  the upgrade names (see "Stored suspensions and home databases take effect").
- **A required password change stays required.** The account must change its
  password before it can do anything else, as before.
- **Passwords, account IDs and home databases are unchanged.** A stored home
  database now takes effect (same section).
- **No account gains access it did not have.** An account that could not log
  in before (suspended, or without a native password) is given nothing. This
  holds for an upgrade from an earlier DozerDB release; a system database
  written by Neo4j Enterprise Edition is different (see "Security records
  from another edition" under "What is not converted").
- **Accounts created after the upgrade** get normal enforcement: only the
  `PUBLIC` role until an administrator grants one. This applies from the first
  start with authentication enabled (see "Authentication disabled" below).

The grant is one system transaction: the roles, the memberships and the policy
version commit together or not at all. A server that stops before the commit
leaves the installation as the earlier release wrote it, and the next start
makes the grant once; a server that stops after the commit starts with the
converted policy and repeats nothing.

### Stored suspensions and home databases take effect

DozerDB releases before 2.0.0 accepted `ALTER USER ... SET STATUS SUSPENDED`
and `ALTER USER ... SET HOME DATABASE` (and the same clauses of `CREATE
USER`), stored the value and did not act on it: a suspended account could
still log in, a session that named no database opened the default database,
and `SHOW USERS` showed `null` for both. With authentication enabled, this
release acts on what is stored, as Neo4j Enterprise Edition does:

- **An account stored as suspended cannot log in** after the upgrade, over
  Bolt, HTTP or Browser, and the upgrade gives it no role (a reviewed
  migration plan may name roles for it; it stays suspended all the same, and
  the warning lists them). If someone ran
  `SET STATUS SUSPENDED` on an earlier release and the account stayed in use,
  it stops working at the upgrade. An administrator re-enables it and gives it
  the access it needs:

  ```cypher
  ALTER USER reporting SET STATUS ACTIVE;
  GRANT ROLE reader TO reporting;
  ```

- **A stored home database is used.** A session of that account that names no
  database (a driver session without a database, `cypher-shell` without `-d`,
  Browser after it connects) opens the home database, where it opened the
  default database before. Sessions and HTTP requests that name their database
  are unaffected. A stored home database that does not exist takes no effect
  until it is created, as in Neo4j: such a session opens the default database
  meanwhile, and the account is named at the upgrade all the same. Privileges
  on the home database, the `PUBLIC` role's access among them, keep meaning
  the stored home database while it does not exist. An account whose only
  access is `PUBLIC` is therefore refused at the default database until its
  home database is created; accounts the upgrade kept are administrators and
  are not affected. To go back to the default database:

  ```cypher
  ALTER USER reporting REMOVE HOME DATABASE;
  ```

The start that converts names every such account, once:

- `security.log` receives one WARN entry per account, attributed to
  `local-upgrade`:
  `action=UPGRADE_SUSPENSION_ENFORCED ... outcome=IN_EFFECT ... account=<name>`
  for an account kept suspended, and
  `action=UPGRADE_HOME_DATABASE_APPLIED ... outcome=IN_EFFECT ... account=<name> homeDatabase=<database>`
  for a stored home database.
- `neo4j.log` and `debug.log` receive one warning per account with the same
  facts and the command that undoes it.

Unlike the warning for kept administrators below, these are written at that
one start only. An earlier release cannot show the stored values, so they
cannot be listed before the upgrade; afterwards this lists them:

```cypher
SHOW USERS YIELD user, suspended, home WHERE suspended OR home IS NOT NULL;
```

With authentication disabled neither value is acted on, as before, and `SHOW
USERS` shows what is stored.

### The warning, and how an account is reviewed

Keeping access means every existing active account is an administrator until
you decide otherwise. The server makes that visible:

- At the start that converts, `security.log` receives one
  `action=UPGRADE_GRANT_ADMIN ... account=<name>` entry per account and one
  `UPGRADE_POLICY` entry, attributed to `local-upgrade`.
- At that start and **every later start**, `neo4j.log` and `debug.log` receive
  a warning that names each account not yet reviewed, and `security.log`
  receives one WARN entry per account:
  `action=UPGRADE_ACCESS_UNREVIEWED ... outcome=REVIEW_PENDING ... account=<name>`.

An account stops being named once an operator has reviewed it. Exactly these
actions review an account:

- a `GRANT ROLE ... TO <account>` or `REVOKE ROLE ... FROM <account>` command
  that succeeds for a role other than `PUBLIC`. This includes
  `GRANT ROLE admin TO <account>` for an account that should stay an
  administrator: the command changes no membership but records your decision;
- dropping the account (`DROP USER`);
- applying a migration plan (below), which reviews every account at once.

Nothing else does: changing a password, a home database or the account's
status, renaming it, or changing the privileges of a role leaves the account
listed. Each review is recorded in `security.log` with the action
`UPGRADE_ACCESS_REVIEWED`, by the administrator who made it. Like any role
change, a review ends the reviewed account's open transactions, also a
`GRANT ROLE` that changes no membership. Any administrator can review
accounts, so every account the upgrade kept can review itself and the others
until it is narrowed. The server refuses a command that would remove the last
administrator, so a review cannot lock everyone out.

To narrow one account, for example an application account that only reads:

```cypher
REVOKE ROLE admin FROM reporting;
GRANT ROLE reader TO reporting;
```

### Narrowing every account in one reviewed step

While at least one account is still unreviewed, every start writes a preflight
report next to the native auth store (by default
`data/dbms/dozerdb-security-preflight.json`). The report lists, for every
account, its name and stable ID, its current roles, whether the upgrade kept
it as an administrator and it is still unreviewed, whether it is suspended,
whether a password change is required and whether it can serve as the recovery
administrator, together with a plan template. It contains no password or
credential material.

Write a plan from that report as described under "Writing the plan" and
restart. The plan replaces the role memberships of every account with the ones
it states, suspends the accounts it marks `SUSPENDED`, and counts as the review
of every account. A plan can assign the built-in roles only, so an account's
membership of a role you created since is removed; grant it again afterwards.
A plan that is not acceptable is refused with every problem listed, the server
does not start, and nothing changes: remove or correct the file. Changing a
role membership after the report was written makes a plan written from it
stale; the refused start writes the current report.

Once every account is reviewed, the report is no longer written and a plan
file has no effect.

## Hardened profile: a reviewed plan is required

With `dbms.security.hardened=true`, the upgraded server inspects the accounts,
refuses to start, and writes the preflight report. It creates no security
policy, role or membership and changes no account. The startup error names the
report and the plan file the server expects. The report lists the authority
each account has today (`FULL` for every active account). Starting again
without a plan produces the same inventory and still changes nothing.

The server starts only with an accepted plan, so no account keeps or gains
authority without your decision. The same happens in the default profile when
a plan file is already present at the first start: the plan is applied instead
of the default grant, and an unacceptable plan refuses the start.

An installation that first started in the default profile already has a
policy, with the access that start kept. Enabling the hardened profile on it
is refused while any account the upgrade kept is still unreviewed: the server
does not start, changes nothing, writes the current preflight report, and the
startup error names each unreviewed account and the two ways forward:

- restart in the hardened profile with a reviewed migration plan written from
  that report (see "Writing the plan"), which reviews every account at once;
- or start in the default profile, review each named account with
  `GRANT ROLE` or `REVOKE ROLE`, or remove it with `DROP USER`, and then enable
  the hardened profile again.

Once every account is reviewed, the hardened profile starts on that policy.

## Writing the plan

Copy the `planTemplate` from the report to `data/dbms/dozerdb-security-migration.json`
and give every account one reviewed disposition:

```json
{
  "format": "dozerdb-security-migration/1",
  "installation": "<installation from the report>",
  "inventory": "<inventory from the report>",
  "recoveryAdministrator": "alice",
  "identities": {
    "alice": {"roles": ["admin"]},
    "bob": {"roles": ["reader"]},
    "erin": {"roles": ["editor"]},
    "carol": {"disposition": "PUBLIC_ONLY"},
    "dave": {"disposition": "SUSPENDED"},
    "neo4j": {"disposition": "SUSPENDED"}
  }
}
```

- `roles` assigns one or more built-in roles: `reader`, `editor`, `publisher`,
  `architect` or `admin`. Every account also has the implicit `PUBLIC` role.
- `PUBLIC_ONLY` keeps the account with only the `PUBLIC` role: it can connect to
  its home database but has no graph, schema or administration authority.
- `SUSPENDED` keeps the account and its password but refuses authentication
  until an administrator reactivates it.
- `recoveryAdministrator` names an active account with a native password that
  the plan maps to `admin`. It is the administrative route after conversion.

If the server has started since your backup, take another offline backup of
the system database before you restart with the plan.

## Applying the plan

Restart the server with authentication enabled. Before it serves any client,
the server checks the plan and refuses it, changing nothing, when:

- an account has no disposition, still says `REVIEW_REQUIRED`, names an
  unknown role or has both `roles` and `disposition`;
- the plan names an account that does not exist;
- the accounts changed since the report (an account was created, dropped,
  renamed or recreated, or, on an installation that already has roles, a role
  membership changed): review the new report the refused start wrote;
- the plan was prepared for a different installation;
- the recovery administrator is missing, inactive, lacks a native password or is
  not mapped to `admin`;
- the system database contains something that cannot be converted (see
  "What is not converted"): in either profile, DozerDB policy records left
  without their policy state by an interrupted change; in the hardened profile,
  before the installation has a policy, security records from another edition;
- the file is not a strict JSON object (it repeats a key at any depth, has
  trailing data or exceeds the nesting, string or number size limits) or has an
  unknown field.

The error lists every problem found. An accepted plan is applied in one system
transaction: the role assignments, suspensions and policy version commit
together or not at all. Passwords, password-change requirements,
account IDs and home databases are kept. A server that stops before the commit
leaves the installation unconverted, and the next start with the same plan
converts it once; a server that stops after the commit starts with the
converted policy and does not repeat the conversion. The same holds for a plan
that narrows the access the default profile kept.

Each converted account produces a `MIGRATE_USER` entry in `security.log` and
the whole conversion a `MIGRATE_POLICY` entry, attributed to
`local-migration`. They are written once, at the start that converts, right
after the conversion commits (see
[security log](security-audit.md#changes-without-an-authenticated-user)).

After the plan is applied, the plan file has no further effect. Editing it cannot change
the converted policy; the server logs a warning while a different plan file is
present. Change roles, privileges and account status with the administration
commands, for example `GRANT ROLE reader TO carol` or
`ALTER USER dave SET STATUS ACTIVE`, as the recovery administrator.

## What is not converted

- **Security records from another edition.** A system database written by
  Neo4j Enterprise Edition can hold records DozerDB does not use: role records
  and their memberships, privileges linked to those roles, a stored privilege
  policy version, authentication rules, user tags and external authentication
  links.

  DozerDB opens such a system database. Neo4j keeps the system database in the
  `aligned` store format by default, whatever `db.format` says, so a system
  database copied from an Enterprise `data` directory, or loaded with
  `neo4j-admin database load` from an Enterprise dump or full backup, starts on
  DozerDB. On this release line DozerDB also opens Enterprise user databases
  in the `aligned`, `standard` and `block` formats: `block` is Neo4j
  Community's default format from Neo4j 2026.11 on. Databases in the
  `high_limit` format or the multiversion block format, which only Enterprise
  Edition provides, do not start. These statements come from Neo4j
  Community's source code; DozerDB has not been run on a store written by
  Neo4j Enterprise Edition.

  What the first start with authentication enabled does on a system database
  that holds such records:

  - **Default profile, no plan file:** the server starts. Every active account
    with a native password becomes a member of `admin`, as on any other
    existing installation, also an account Enterprise Edition limited to
    other roles or restricted with `DENY`. Suspended accounts stay suspended
    and get no role. The Enterprise records are ignored, and a warning names
    them at every start (below).
  - **Default profile, plan file present:** the plan gives every account the
    roles or disposition it names, and no account becomes an administrator
    unless the plan says so. The Enterprise records do not refuse the plan;
    they are ignored and named at every start all the same.
  - **Hardened profile:** the first start refuses, with or without a plan, and
    changes nothing (see the end of this item).

  **Moving from Neo4j Enterprise Edition:** review every account before the
  installation is used in production. Without a plan, every active account
  is an administrator until you narrow it. To restrict accounts at the
  conversion itself, have a plan file in place at the first start: put a file
  containing `{}` at the plan path (`data/dbms/dozerdb-security-migration.json`
  by default) before that start. The start refuses the file, changes nothing
  and writes the preflight report; write the plan from that report as
  described under "Writing the plan" and start again.

  In the default profile the records from the other edition are ignored and
  left as they are: never converted, changed or deleted. They grant, deny
  and restrict nothing, so a denial stored there does not carry over. A stored
  external link links no external identity to its account, also with
  `dbms.security.require_local_user=true`; to use such a link, an
  administrator removes it with `ALTER USER ... REMOVE AUTH` and sets it again
  with `ALTER USER ... SET AUTH`, which makes it a link of this installation.
  The server cannot tell where a stored external link came from: every
  external link that exists at the first start with authentication enabled is
  ignored in this way, also one set on this release while authentication was
  disabled, and the warning counts them as links stored before the security
  policy existed.

  Every start writes a warning to `neo4j.log` and `debug.log` and one WARN
  entry `action=UPGRADE_IGNORED_STORED_POLICY ... outcome=IGNORED` to
  `security.log`. Both name each kind of ignored record with its count, never
  a name, identifier, tag or other value, and point to the migration plan. The
  preflight report lists them under `ignoredFromAnotherEdition`. For such a
  store the warning is permanent: no DozerDB command removes the role,
  privilege, authentication rule, tag or version records. Only the external
  links leave the count, each when an administrator sets it again.

  To bring the other edition's access rules across, export them as commands
  from the source (for example with `SHOW PRIVILEGES AS COMMANDS`) and replay
  them as an administrator. Supported grants and denials are kept, including
  denials that override grants; unsupported commands are refused rather than
  accepted without effect. To narrow the access the upgrade kept, use a
  migration plan or the role commands described above.

  In the hardened profile, an installation without a policy that holds such
  records does not start, and a plan is refused: the hardened profile does not
  convert it while they are present. Start it once in the default profile,
  with a plan file or by reviewing every account afterwards, then enable the
  hardened profile; the records stay ignored and the warning continues.
- **Downgrades.** A DozerDB release from before enforced roles does not read
  the converted policy and would give every authenticated user unrestricted
  access again; it cannot be changed to refuse. Never start such a release on a
  converted system database; restore the required backup taken before the first
  start instead. This release and later ones refuse to start on a security
  policy whose schema version they do not support, for example one written by a
  newer release, rather than ignoring it.
- **Authentication disabled.** Nothing on this page happens while
  `dbms.security.auth_enabled=false`: no role is created, no account is
  granted anything and no plan is read. The conversion runs at the first start
  with authentication enabled. It opens no recovery service and no connector
  beyond the normal configuration. Every active account with a native password
  that exists at that first start is kept as an administrator, whenever it was
  created: also an account created on this release while authentication was
  disabled, including on a new installation first started with authentication
  disabled.

## Differences from Neo4j

DozerDB keeps Neo4j's setting names, administration commands and built-in role
names. It differs in these points:

- **An upgrade keeps every existing account's access by default.** When an
  installation has users but no roles, Neo4j gives the `admin` role to one
  default administrator only and leaves every other account with `PUBLIC`.
  Neo4j chooses that administrator automatically, or takes the one named with
  `neo4j-admin dbms set-default-admin`, which writes `admin.ini` beside
  `auth.ini`, and fails with status `51N7A` ("No admin user candidate is
  found") when it cannot choose. DozerDB instead makes every existing active
  account an administrator, because its earlier releases gave every
  authenticated user unrestricted access: Neo4j's rule would break the reads
  and writes of every application account at the upgrade. The installation is
  then no less secure than before the upgrade, each such account is named in a
  warning at every start until an operator reviews it, and accounts created
  afterwards get `PUBLIC` only, as in Neo4j. DozerDB ignores `admin.ini`.
- **The hardened profile requires a reviewed plan.** With
  `dbms.security.hardened=true`, DozerDB neither keeps the earlier access nor
  picks a default administrator: an existing installation does not start until
  an operator-reviewed plan names a recovery administrator and gives each
  account its roles or disposition. Silently promoting accounts to full
  administration is not good security practice, so the profile for
  installations that choose strictness leaves the decision to an operator.
  For the same reason the hardened profile does not start on a policy whose
  kept accounts are not all reviewed.
- **Security records from another edition are named at every start.** Neo4j
  Community Edition also starts on a system database that holds Neo4j
  Enterprise Edition role, privilege, authentication rule, tag and external
  link records and does not use them: it gives every user who logs in with a
  native password full access, never resolves an external link, and leaves
  the records untouched. DozerDB likewise ignores and keeps them, and keeps
  existing access as described above, but it says so: a warning and a
  `security.log` entry at every start name each kind of record with its count.
  Stored external links are not used even when DozerDB's own external links
  are enabled, until an administrator sets them again. In the hardened profile
  such a store is not converted. On Enterprise Edition those roles and
  denials restricted the accounts; in DozerDB's default profile, without a
  plan, every active account with a native password becomes an
  administrator, so an account Enterprise restricted gains access. Why: an
  operator moving from Enterprise Edition should know that its stored
  denials and links no longer apply, and can restrict every account at the
  conversion with a plan.
- **A stored suspension or home database is named when it starts to apply.**
  Neo4j Enterprise Edition enforces a suspension and uses a home database from
  the moment they are set, so an upgrade has nothing to announce. DozerDB
  releases before 2.0.0 stored both without acting on them. At the first start
  with enforced roles DozerDB enforces what is stored, as Neo4j does, and
  names each affected account once in `security.log`, `neo4j.log` and
  `debug.log` (see "Stored suspensions and home databases take effect"). Why:
  the stored value is what an administrator asked for, and an account that
  stops logging in, or a session that opens another database, must not come
  as a surprise.
- **A home database that does not exist moves the session, not the
  privileges.** Neo4j answers `SET HOME DATABASE` for a database that does not
  exist with the notification that the command "will not take effect until
  this database is created". In DozerDB a session
  that names no database opens the default database meanwhile, and a privilege
  on the home database still means the stored one, so an account that holds
  only `PUBLIC` is refused at the default database. Why: applying
  home-database privileges to the default database would give the account
  access an administrator did not grant.
- **Unsupported policy versions.** DozerDB refuses to start on a security
  policy schema version it does not support instead of starting without it,
  so a policy written by a newer release is never silently ignored.
