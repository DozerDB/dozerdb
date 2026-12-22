# Backing up and restoring a secured installation

With authentication enabled, DozerDB keeps its security policy (users, roles,
memberships, grants and denials) and the native credentials in the `system`
database. Security events are in `security.log`, not in the data directory
(see [security log](security-audit.md)). What these
grant also depends on the configuration in `neo4j.conf` (for the Docker image,
also the `NEO4J_*` variables): the hardened profile
(`dbms.security.hardened`), the authentication and authorization providers,
`dbms.security.require_local_user`, each identity provider's settings and its
`group_to_role_mapping`. A backup that is meant to bring back the same
security must hold all three: the `system` database, the graph databases and
the configuration. Keep the server's `security.log` files the way you keep
any audit log; a restore does not bring them back and does not need them.

## Supported method: offline dump and load

DozerDB runs on Neo4j Community, so the supported backup is the offline one:
stop the server, dump every database with `neo4j-admin database dump`, and
load the dumps with `neo4j-admin database load` into a stopped installation
before it starts.

```sh
# Stop the server, then:
bin/neo4j-admin database dump system --to-path=/backups
bin/neo4j-admin database dump neo4j --to-path=/backups

# Restore into a stopped installation of the same release:
bin/neo4j-admin database load system --from-path=/backups --overwrite-destination=true
bin/neo4j-admin database load neo4j --from-path=/backups --overwrite-destination=true
```

Copy `conf/neo4j.conf` (and any other file of `conf/`) with the dumps; with
the Docker image, keep the files you mount at `/conf` or in the folder that
`NEO4J_CONF` names, and the `NEO4J_*` variables and secrets you start the
container with. A file that `NEO4J_AUTH_PATH` or a `NEO4J_*_FILE` variable
names is left out of the configuration the server reads (`conf`, or the
private copy under `/tmp` with `--user`) when it lies in a `NEO4J_CONF`
folder, so back up the secret itself separately. Any other secret in a
`NEO4J_CONF` folder is copied, so keep it outside that folder. A secret file
placed in a mounted `/conf` is copied too, as with Neo4j's image, and so is
in a backup of `conf` and in the `dump-config` output: keep secret files
outside `/conf`. A value read from a `NEO4J_*_FILE` variable that sets a
setting is written into `neo4j.conf`, which then holds it in plain text.

Dump every other graph database the same way. With the Docker image, run the
same commands in a container on the stopped server's `/data` volume, for
example `docker run --rm -v dozerdb-data:/data -v dozerdb-backups:/backups
<image> neo4j-admin database dump system --to-path=/backups`; the `/backups`
volume must be writable by the `neo4j` user (UID 7474).

Keep backups at least as protected as the installation: a dump of `system`
contains every account's salted password hash and the whole security policy.
Use encrypted storage where your
deployment requires it; DozerDB does not encrypt dumps.

## What a restore keeps

After loading a backup into a fresh installation of the same release, the
release check `recovery` verifies on the plugin, the Unix archive and the
Docker image, with real HTTP and Bolt clients:

- the same users, roles, memberships, suspensions, privileges (as `SHOW
  PRIVILEGES AS COMMANDS` lists them), graph data and indexes;
- the same links of users to identity providers (as `SHOW USERS WITH AUTH`
  lists them, provider and ID); a linked user without a native password still
  cannot sign in with one, and one with a native password keeps exactly its
  roles;
- the security log: the origin's log holds the migration and the schema
  change; the restored server replays nothing into its own log, and its next
  policy change is logged there with the restored policy's revision
  continued;
- the same enforcement: a user limited by a role and a denial stays limited,
  an account with only `PUBLIC` still sees no data, a suspended account still
  cannot sign in, and none of them can grant itself more;
- the restored credentials: the fresh installation's own initial password
  (`neo4j-admin dbms set-initial-password` or the image's `NEO4J_AUTH`) has no
  effect on a restored `system` database, so a restore never resets the
  administrator.

A converted installation stays converted after a restore: the migration plan
file is not part of the backup and is not needed again.

## Limits

- **Online backup** (`neo4j-admin database backup` and `restore`) is a Neo4j
  Enterprise capability that DozerDB does not provide. Stop the server for a
  consistent backup.
- **The security log is not in the dumps.** `security.log` lives in the
  log directory. Collect or archive it separately; the restored server
  starts a log of its own.
- **The configuration is not in the dumps.** Loading the dumps into an
  installation with another configuration keeps the stored policy but not its
  effect: for example, links of users to an identity provider take effect only
  with `dbms.security.require_local_user=true`, and an identity's provider
  roles come from that installation's `group_to_role_mapping`. Restore the
  configuration with the dumps. The release check `recovery` compares the
  stored links after a restore on a server without an identity provider; it
  does not sign in through an identity provider after the restore.
- **Older backups restore older policy.** Loading a `system` dump taken before a
  change brings back the policy of that time, including grants since revoked;
  the policy revision of the restored database is the one of that time.
- **Earlier releases.** A DozerDB release from before enforced roles does not
  read the policy and would give every authenticated user unrestricted access
  on a converted or restored `system` database. Never start one on it (see
  [upgrading to enforced roles](security-migration.md)). This release and later
  ones refuse to start on a policy schema they do not support.
- **Windows.** The Windows archive ships the same `neo4j-admin`; its restore has
  not been run on Windows by the release checks.

## Differences from Neo4j

- Neo4j Enterprise offers online backup and restore of a running server;
  DozerDB supports the offline dump and load of Neo4j Community only.
