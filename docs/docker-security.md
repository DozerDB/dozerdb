# Docker image file permissions, users and secrets

The DozerDB image accepts the variables, mounts and commands of the official
Neo4j image. It differs in how it protects files, which user IDs it runs as,
what the server inherits from the container's environment, and how quickly
it stops.

## File permissions

- Nothing in the image is world-writable, and no file keeps a set-user-ID or
  set-group-ID bit. The build tools used for `su-exec` are removed.
- The product (`bin`, `lib`, `plugins`, `labs`, `web` and the rest of
  `/var/lib/neo4j`) belongs to root and is read-only for the server, so the
  server cannot replace its own code or add a plugin to the image's `plugins`
  folder. In the image, `conf` belongs to root too; a start as root writes
  the configuration there and keeps it root's, readable by the `neo4j` group
  (see below), and a start with `--user` leaves it unchanged and uses a
  private copy. A mounted `/plugins`
  folder is different: the server can write it whenever its user can, and
  started as root with `NEO4J_PLUGINS`, the entrypoint gives a mounted
  `/plugins` that `neo4j` cannot write to `neo4j` (as Neo4j's image does) so
  that it can install the plugins there. Mount `/plugins` read-only, without
  `NEO4J_PLUGINS`, to keep the server from changing it.
- `/data`, `/logs`, `/metrics`, `run` and `import` belong to the `neo4j` user
  (UID 7474) and the root group, with no access for other users.
- The server starts with the umask of the container (`0022` unless the
  container runtime sets another), as with Neo4j's image: the files it
  creates in a mounted folder (logs, dumps, metrics) are readable on the
  host. With the hardened profile it starts with umask `0027`; see "Hardened
  profile".
- Started as root (the default), the entrypoint gives the certificates to
  `neo4j` with no access for others, removes access for other users from
  `/data`, `/logs` and `/metrics` (also when they come from an earlier image,
  which made them world-writable), and runs the server as `neo4j`.
  `SECURE_FILE_PERMISSIONS=yes` leaves mounted folders unchanged, as in
  Neo4j's image.
- Started as root, the configuration the server reads
  (`/var/lib/neo4j/conf`) belongs to root and the `neo4j` group, folders
  `750` and files `640`: the server reads it and cannot change, add, remove
  or replace a file of it. A server that is taken over therefore cannot turn
  authentication off, drop the hardened profile or plant a link for the next
  start of the container, when the entrypoint writes that configuration
  again as root.
- Started as root, the entrypoint neither writes nor changes an owner
  through a link in a folder the server's user can write: a `/data/dbms`
  that is a link is left alone with a warning, and a link in the place of a
  plugin it installs into `/plugins` (written to a new file and moved into
  place), or of a file `dump-config` writes into `/conf`, is replaced by the
  file.
- When it sets the owner of a folder's contents, the entrypoint follows no
  symbolic link and leaves every file with more than one hard link unchanged,
  with a warning: such a file can be a link, made by the server's user, to a
  file of the product, whose owner and mode must stay as they are.
- A folder mounted at or inside `/var/lib/neo4j/certificates`, `run` or
  `import` is given to `neo4j` with the rest of that directory, as in Neo4j's
  image, and one mounted at or inside `/var/lib/neo4j/conf` is given to root
  and the `neo4j` group with the rest of the configuration. Mount
  configuration, certificates and import files at `/conf`, `/ssl` and
  `/import` instead: the entrypoint reads those and never changes them.

## User IDs

| How the container starts | Result |
| --- | --- |
| As root (no `--user`) | The server runs as `neo4j`. Mounted `/data`, `/logs` and `/metrics` folders it cannot write are given to `neo4j`, as in Neo4j's image. |
| `--user 7474:7474` | Runs as `neo4j` with the image's folders and volumes. |
| `--user <uid>:0`, or `--user <uid>:<gid> --group-add 0` | Any user ID in the root group, as OpenShift and similar platforms start containers, runs with the image's folders and new volumes. |
| `--user <uid>:<gid>` with `/data`, `/logs` and `/metrics` mounted from folders that user owns | Runs as that user. |
| `--user <uid>:<gid>` with only `/data` and `/logs` mounted from folders that user owns (the form Neo4j documents) | Runs as that user. It cannot write the image's `/metrics`, so the CSV metrics go to a private directory under `/tmp` inside the container (mode `700`), and the log says so. Each start replaces that directory, removing the CSV files of the earlier start. Mount a writable `/metrics` to keep them; a mounted `/metrics` it cannot write is refused. |
| `--user <uid>:<gid>` without such mounts and without the root group | Refused at startup with the permissions advice: the image's folders are not writable by every user. |

A server that does not run as root gets a private copy of the configuration
(a directory under `/tmp` only it can read), because the image's `conf` is
read-only. Each start replaces it and removes the copy of the earlier start
of the same container. Its plugins are installed from `NEO4J_PLUGINS` only
into a mounted `/plugins` folder it can write; otherwise startup is refused
with that advice.

## Configuration folders

The configuration comes from the files of a folder mounted at `/conf`, or of
the folder that `NEO4J_CONF` names when it is given to the container (as with
Neo4j's image). Either folder is a read-only source: the entrypoint copies its
files into the configuration the server reads (`/var/lib/neo4j/conf` started
as root, the private copy otherwise), adds the image's defaults and the
`NEO4J_*` settings to that copy, and never changes, empties or takes over the
folder itself, so it can be mounted read-only (only the `dump-config` command
writes, into `/conf`). When `NEO4J_CONF` names a folder other than `/conf`,
files mounted at `/conf` are not used, and the log says so.

The two folders are copied differently:

- From a `NEO4J_CONF` folder, the whole tree is copied with its structure,
  so the server reads what Neo4j's server would read from the folder itself.
  A symbolic link is copied as the file or folder it names, wherever that
  is, and entries whose names begin with `..` are skipped: those are the
  hidden folders that a Kubernetes ConfigMap or secret mount links its files
  into, and Neo4j's server reads no hidden entry. This is the layout of
  Neo4j's Helm chart, which sets `NEO4J_CONF=/config/` and mounts
  `neo4j.conf`, `server-logs.xml`, `user-logs.xml` and `neo4j-auth` as
  folders inside it.
- A `neo4j.conf` directory of one file per setting stays one: each file in it
  is a setting named after the file, and the whole content of the file is
  its value. The image's defaults and the `NEO4J_*` settings are written into
  that directory as files of the same form (a value with no line break after
  it; a further `server.jvm.additional` value on a line of its own).
- The tree is read with the rights of the user the server runs as, as
  Neo4j's server reads it: started as root, the entrypoint checks and copies
  it as `neo4j`, so a link reaches only what `neo4j` can read. The copy runs
  with an environment holding only `PATH`, so a link to the copying
  process's own environment copies no password (with `--user`, a link to
  `/proc/1/environ` still reaches the container's environment while the
  entrypoint prepares the start; see "Secrets"). The files that
  `NEO4J_AUTH_PATH` and the `NEO4J_*_FILE`
  variables name are left out of the copy, matched by path and by file
  (device and inode, recorded by root before the copy, so a hard link or a
  bind mount of the same file matches even where the server's user cannot
  reach the secret's own path), with a log line naming each. A copy of a
  secret, or a second mount of the same Kubernetes Secret, is a different
  file and is copied, as is any other secret in the folder. A broken link, a
  special file or an entry that user cannot read (a file only root can read
  among them, apart from the secret files left out), anywhere in the tree
  outside the `..` entries, stops the start (exit 1), and the log names it.
  So does a failed copy or listing (a link loop, for example), and a setting
  the entrypoint would write as a name the server does not read: a name
  beginning with `.`, or a name that is a folder or a link in the
  `neo4j.conf` directory. The tree is checked before the configuration is
  replaced. A `NEO4J_CONF` that is not a directory, or that contains or lies
  inside the configuration folder the server reads, stops the start too.
- A `NEO4J_*` variable whose name, after `NEO4J_`, has no lower-case letter
  is not a setting and is ignored, with its name (never its value) in the
  log: every Neo4j and plugin setting has a lower-case letter, while
  Kubernetes injects `NEO4J_SERVICE_HOST`, `NEO4J_PORT`,
  `NEO4J_PORT_7687_TCP_ADDR` and the like into a pod for a Service named
  `neo4j`, as with Neo4j's Helm chart.
- From a mounted `/conf`, the copy is the one of Neo4j's image: every regular
  file of the folder and of its sub-folders is copied into the one
  configuration folder, and symbolic links are not copied. When two files
  have the same name, one replaces the other, and which one is kept depends
  on the order in which `find` lists them. A file that cannot be copied, such
  as a file the container's user cannot read, stops the start (exit 1), and
  the log names it. A Kubernetes ConfigMap mounted at `/conf` works this way:
  its top-level links are skipped, and the files they name, which lie in a
  hidden folder of the mount, are copied. With the hardened profile, `/conf`
  is read as a `NEO4J_CONF` folder instead; see "Hardened profile".

After the copy and the settings, the configuration admits no other user,
whatever the modes and owners of the source: started as root it belongs to
root and the `neo4j` group (files `640`, folders `750`); with `--user` the
private copy belongs to that user (files `600`, folders `700`).

The log of a start with `--user`, or with a `NEO4J_CONF` folder, names the
configuration the server reads. A command run with `docker exec` does not
inherit the entrypoint's environment. So `docker exec ... neo4j-admin` reads
`/var/lib/neo4j/conf` when the container was given no `NEO4J_CONF`, which is
the configuration the server reads when it was started as root. It reads the
unchanged source folder, without the image's defaults and the `NEO4J_*`
settings, when the container was given one, and the image's own
configuration, not the private copy, when the server runs with `--user`. In
the last two cases give `neo4j-admin` the folder the log names:

```
docker exec --env NEO4J_CONF=/var/lib/neo4j/conf <container> neo4j-admin ...
docker exec --env NEO4J_CONF=/tmp/dozerdb-<host name>-conf.<suffix> <container> neo4j-admin ...
```

Run it as the server's user (`docker exec` runs as the container's `--user`,
or add `--user neo4j` to a container started as root), so that the files it
creates belong to that user.

## Temporary files

The private configuration copy, the private metrics directory and the
initial-password argument file are created under `/tmp` (or `TMPDIR`), with
names that carry the container's host name: `dozerdb-<host name>-conf.*`,
`dozerdb-<host name>-metrics.*` and `dozerdb-<host name>-password.*`. Each
start removes the ones of earlier starts that carry its host name and belong
to its user, since the container's `/tmp` outlives a restart. Do not share
`/tmp` between containers (a bind mount of the host's `/tmp`, or one
`emptyDir` mounted into several containers of a Kubernetes pod): the server's
private files are then visible to every container with the same user ID, and
two containers with the same host name (`--hostname`, or the containers of
one pod) remove each other's files at their next start. For the same reason,
do not run the entrypoint again with `docker exec` in a running container.

## Secrets

Pass the initial password and other secret settings through files rather than
plain variables: `NEO4J_AUTH_FILE`, `NEO4J_AUTH_PATH` and any `NEO4J_*_FILE`
variable, as in Neo4j's image (for example a Docker or Kubernetes secret).

A plain variable such as `-e NEO4J_AUTH=...` is part of the container's
configuration: `docker inspect` shows it, and every command run with
`docker exec` starts with it in its environment, whatever the entrypoint does.

Inside the running container no process keeps it. The entrypoint is the
container's first process. Once it has applied the initial password and
written the settings into the configuration, it removes the secret variables
from its environment, and only then starts `tini` (which forwards signals and
reaps processes) in its own place, and through it the server. So neither
`tini`, as the first process, nor the server, nor a process the server starts
holds those variables, and `/proc/1/environ` shows none of them, started as
root or with `--user`. The secret variables are:

- `NEO4J_AUTH`, `NEO4J_AUTH_PATH` and every variable set from a `_FILE`
  variable;
- a setting variable whose name contains `pass`, `secret`, `token`,
  `credential`, `private_key` or `api_key` (with any number of underscores,
  none for `apikey`, in any case): key and keystore passwords, an LDAP
  system password, API tokens and keys;
- every `NEO4J_dbms_security_oidc_*` variable, since the parameters of an
  identity provider can carry a client secret;
- `NEO4J_server_jvm_additional`, or the older `NEO4J_dbms_jvm_additional`,
  when its value contains one of those words (a `-D` system property with a
  password).

Every other `NEO4J_*` setting variable stays in the server's environment, as
with Neo4j's image, so a plugin or a script that reads one still finds it.
The entrypoint judges by the name only: a secret passed as a plain variable
under a name without those words (`pwd`, for example, or a URL setting that
carries `user:password@`) stays in the environment. Pass it through
a `_FILE` variable, or use the hardened profile, which removes every setting
variable (see "Hardened profile"). The variables that are not settings
always stay: `NEO4J_HOME`, `NEO4J_CONF`, `NEO4J_EDITION`, `NEO4J_DEBUG`,
`NEO4J_PLUGINS`, the `_FILE` variables (which hold paths), the variables
without a lower-case letter and every variable that does not begin with
`NEO4J_`.

Three limits remain. While the entrypoint prepares the start (a few seconds,
longer when it downloads plugins), it holds the container's environment as
the first process, and under `--user` the commands it runs have the same
user ID and could read it. A container started with another init process
(`docker run --init`, or a pod that shares its process namespace) has that
process, or the pod's, as the first one, with the container's whole
environment for as long as it runs. And `docker inspect` and `docker exec`
always see plain variables. So still pass every secret through a `_FILE`
variable or `NEO4J_AUTH_PATH`, never as a plain variable. A `_FILE` secret
keeps its value out of `docker inspect`, `docker exec` and every process
environment, but where the value goes next depends on the variable:

- `NEO4J_AUTH_FILE` and `NEO4J_AUTH_PATH`: the password is given to
  `neo4j-admin dbms set-initial-password`, and the entrypoint writes no
  setting with it. When the file lies in a `NEO4J_CONF` folder, as with
  Neo4j's Helm chart, it is left out of the copy (matched by path and by
  file, so a hard link to it, or a second bind mount of the same file, is
  left out too), and `dump-config` and a backup of `conf` do not carry it. A
  secret file placed in a mounted `/conf` is copied into `conf` like every
  other file there, as with Neo4j's image, and so ends up in the
  `dump-config` output and in backups of `conf`: keep secret files outside
  `/conf`. Keep every other secret, such as a mounted
  credential file that no `_FILE` variable names, outside the `NEO4J_CONF`
  folder too: it is copied into `conf` like the rest of the folder.
- Every other `NEO4J_*_FILE` variable sets a setting, and its value is written
  in plain text into the server's `neo4j.conf` (`apoc.conf` for `apoc.*`
  settings), which is where the server reads its settings from, or into the
  setting's own file when `neo4j.conf` is a directory of one file per
  setting. Started as root, that is `/var/lib/neo4j/conf/neo4j.conf` (mode
  `640`, owned by root with the `neo4j` group, also when it was copied from
  `/conf` or a `NEO4J_CONF` folder): it is in the container's writable layer,
  stays there
  until the container is removed, and `docker cp`, `docker export` and
  `docker commit` include it. Started with `--user`, it is the private
  configuration directory under `/tmp` (mode `700`, files `600`, readable
  only by that user), replaced at each start. The `dump-config` command
  copies it, with the rest of the configuration, into the mounted `/conf`.

Root in the container and the server's user can therefore read these values,
as the server must. Keep such containers, their exports and committed images
as protected as the secrets themselves.

The entrypoint passes the initial password to `neo4j-admin dbms
set-initial-password` in a private argument file (mode `600`, under `/tmp`),
never on a command line that other processes can read. The file is removed
when the command ends or the entrypoint stops; if the container is killed
while the command runs, the next start of the container removes it. The
entrypoint never prints the password: an invalid `NEO4J_AUTH` is reported
without its value, and with `NEO4J_DEBUG` the values read from secret files
are not shown.

`NEO4J_AUTH` sets the initial password of a new installation only; on an
existing or restored `system` database it has no effect.
`NEO4J_AUTH=neo4j/<password>/true` requires the administrator to change that
password before any other operation, and the change is written to
`security.log` attributed to the administrator. `NEO4J_AUTH=none` turns
authentication off; with `dbms.security.hardened=true` the server refuses to
start that way, also when the profile is set in a `neo4j.conf` directory of
one file per setting.

## Hardened profile

With `dbms.security.hardened=true` the image is stricter in four ways. Each
one could stop a setup that works with Neo4j's image, which is why it is not
the default.

- **No setting variable in the server's environment.** Every `NEO4J_*`
  variable the entrypoint wrote into the configuration as a setting is
  removed before `tini` and the server start, not only the ones whose names
  show a secret, so a secret under any name leaves the environment. The
  server reads its settings from its configuration; a plugin or a script the
  server runs that reads a setting from its `NEO4J_<setting>` variable no
  longer finds it.

- **Umask `0027`.** The files the server, `neo4j-admin` and the entrypoint
  create (stores, logs, dumps, metrics, `data/dbms/auth.ini`) are `640` and
  the directories `750`: not readable by other users and not writable by
  their group. Started as root, the owner is UID 7474 (`neo4j`), so a host
  user who is neither 7474 nor in its group cannot read them in a
  bind-mounted folder, and a later container with another user ID of the
  root group cannot write files an earlier one created. To read them on the
  host, start the container with your own user
  (`--user "$(id -u):$(id -g)"`, mounting `/data`, `/logs` and, to keep them,
  `/metrics`), or copy them out with `docker cp`. Logs, dumps and metrics
  describe the data and the users of the database.
- **No links among the image's configuration files.** A symbolic link, or a
  file with more than one hard link, anywhere in `/var/lib/neo4j/conf` stops
  the start (exit 1) before anything is written there, and the log names it.
  Started as root, the entrypoint writes the settings into those files, and
  a link would take that write, or the server's read, to another file. An
  image derived from this one that links a configuration file into `conf`
  must copy the file instead, or mount the configuration at `/conf` or name
  its folder in `NEO4J_CONF`, where links are followed with the rights of
  the server's user.
- **A mounted `/conf` is read as a `NEO4J_CONF` folder.** Its tree is copied
  with its structure, so a `neo4j.conf` in a sub-folder never replaces the
  top-level one; symbolic links are followed with the rights of the server's
  user, so a ConfigMap mounted at `/conf` still works; entries whose names
  begin with `..` are skipped; the files that `NEO4J_AUTH_PATH` and the
  `NEO4J_*_FILE` variables name are left out; and a broken link, a special
  file, an entry the server's user cannot read (a file only root can read
  among them) or a link loop stops the start, with the entry named in the
  log. Every rule of "Configuration folders" for a `NEO4J_CONF` folder
  applies.

The entrypoint decides before it writes anything. The profile is on when the
variable `NEO4J_dbms_security_hardened` is given with any value but `false`;
without the variable, when the top-level `neo4j.conf` of the configuration's
source (the `NEO4J_CONF` folder, the mounted `/conf`, or the image's own
`conf`) sets `dbms.security.hardened` to any value but `false`, as a line of
the file or as the file of that name in a `neo4j.conf` directory. One such
line among several is enough, and a value the entrypoint cannot evaluate (a
command to expand) counts as on: the stricter treatment is applied, and the
server decides whether the value is valid. If the completed configuration
turns the profile on although the entrypoint did not find it there (a
`neo4j.conf` in a sub-folder of `/conf` that Neo4j's copy puts in place of
the top-level one), the start is stopped, and the log says to set it in the
top-level `neo4j.conf` or as the variable.

## Stopping the container

`docker stop` sends the server `SIGTERM` and kills it (exit code 137) if it
has not exited within the grace. The grace is the one the stop is given:
`docker stop --timeout`, Compose's `stop_grace_period`, or your
orchestrator's own (Kubernetes' `terminationGracePeriodSeconds`, 30 s by
default). Without one, Docker's default applies: 10 s as Docker documents
it, though some engines kill sooner. The server
stops its databases first, each with a checkpoint, then the rest of the
server, logs `Stopped.` and exits with code 0.

The image sets `internal.dbms.bolt.netty_server_shutdown_quiet_period`, a
whole number of seconds, to `0` unless you give a quiet period yourself.
Neo4j's default, 5, makes the Bolt server wait twice after the databases
have stopped, so a stop takes just over 10 s and is killed. With `0`, an
idle server stops in well under a second, as root, with `--user` and with
the hardened profile. Like every `internal.*` setting, it is not in the
setting reference of the Neo4j 5.26 Operations Manual (page "Configuration
settings"); later Neo4j versions rename it
`internal.dbms.bolt.netty_server_shutdown_quiet_period_duration`, a name
this version does not accept.

Your own value is kept, and the image writes no default beside it, when it
is given under that name or under the deprecated name the server still
reads (`unsupported.dbms.bolt.netty_server_shutdown_quiet_period`):

- as a `NEO4J_*` variable with a value, such as
  `NEO4J_internal_dbms_bolt_netty__server__shutdown__quiet__period=2`
  (with the hardened profile too, which removes the variable from the
  server's environment after writing it to the configuration);
- as a line of `neo4j.conf` in any form the server reads: `name=value`,
  `name = value`, `name:value`, `name value` or the name alone, with or
  without leading white space (a commented line does not count);
- as the setting's file in a `neo4j.conf` directory of one file per setting.

A transaction still running when the stop begins can delay it by up to
`db.shutdown_transaction_end_timeout` (10 s by default). If your workload
runs long transactions, set the grace explicitly, longer than your
transactions take to end, rather than relying on the default and letting
the stop end in a kill: the databases are then stopped without their final
checkpoint, and the next start recovers them from the transaction log.

## Java runtime

Images built from this source carry Eclipse Temurin 21.0.13.1+2 from the
`eclipse-temurin:21` image pinned by digest in `docker/Dockerfile`. The
required release check `java-runtime` runs the image's `java`. It fails if
the image uses a different Java feature release, reports a version below
`java_minimum` in `release-line.toml`, runs an early-access build or a
runtime other than Eclipse Temurin, or cannot report its runtime version.
Check an installed image with the following command.

```
docker run --rm --entrypoint java <image> -version
```

The current minimum is 21.0.13.1 (`jdk-21.0.13.1+2`), the first Temurin 21
release with the fix for CVE-2026-114938. Which published images are affected
and what to do until you update are in
[Java runtime security updates](SECURITY.md#java-runtime-security-updates).

## Identity and disconnected installation

The release check `recovery` records, for the image it tests: the image ID and
layers, the Java runtime and its security providers, every operating-system
package with its version, every JAR of the Unix archive with its SHA-256, the
release artifacts' SHA-256 sums and the upstream Neo4j pins. These are inputs
for your own vulnerability and provenance review; DozerDB claims no
certification, and a checksum identifies content, not its publisher.

To run without network access, stage before you start:

- the image itself, by digest (`docker save` and `docker load`), and the base
  images `debian:trixie-slim` and `eclipse-temurin:21` if you build it, each
  by the digest that `docker/Dockerfile` names (the build refuses a base
  image named by tag alone, and the `recovery` evidence records the digests);
- every plugin you name in `NEO4J_PLUGINS`: without network access, plugins the
  image does not carry (Open GDS among them) cannot be downloaded, and the
  server starts without them. Mount the JARs into `/plugins` instead;
- for the plugin JAR form, the matching Neo4j Community archive.

## Windows

The Windows archive is checked statically (its layout and contents); the
release checks run no Windows runtime, so no Windows runtime behaviour is
claimed for these protections.

## Differences from Neo4j

- Neo4j's image makes `/data`, `/logs`, `/metrics` and the whole of
  `/var/lib/neo4j` world-writable so that any user ID can run it. DozerDB's
  image makes nothing world-writable: an arbitrary user ID runs in the root
  group or with folders it owns, and is refused otherwise. World-writable
  directories let any process in the container change the database, its logs
  and its code.
- Neo4j's image gives the whole product to the server's user; DozerDB's keeps
  the product read-only for the server.
- Neo4j's image starts `tini` first, which keeps the container's whole
  environment for as long as the container runs, and leaves `NEO4J_AUTH`,
  secret-file values and every `NEO4J_*` setting variable in the server's
  environment. With `--user`, the server's user reads all of it through
  `/proc/1/environ`. DozerDB's entrypoint is the first process and starts
  `tini`, and through it the server, only after removing the secret
  variables: `NEO4J_AUTH`, `NEO4J_AUTH_PATH`, the values read from secret
  files and the setting variables whose names show a secret (see "Secrets"
  for the names and the limits). No process of the running container holds
  them. The other setting variables stay, as with Neo4j's image; a secret
  passed as a plain variable under a name the entrypoint does not recognise
  stays too, and needs a `_FILE` variable or the hardened profile. Until
  `tini` runs, a `docker stop` is acted on when the entrypoint's current
  command ends, not at once.
- With the hardened profile, DozerDB's image removes every setting variable
  from the server's environment, which Neo4j's image never does. A plugin or
  a script the server runs that reads a setting from a `NEO4J_<setting>`
  variable no longer finds it there; settings are in the configuration.
- Neo4j's image gives the configuration (`/var/lib/neo4j/conf`) to the
  server's user. Started as root, DozerDB's keeps it root's and lets the
  server's group read it (`750`/`640`), so the server cannot rewrite the
  configuration of its next start. Nothing the server does needs to write
  there; a tool run with `docker exec --user neo4j` that edits a file in
  `conf` must run as root instead.
- Neo4j's entrypoint, started as root, follows links in folders the server's
  user can write: it changes the owner of whatever `/data/dbms` names,
  writes a plugin through a link of the plugin's name in `/plugins`, and
  `dump-config` writes through links in `/conf`. DozerDB's leaves a
  `/data/dbms` link alone, with a warning (`neo4j-admin`, running as the
  server's user, then reaches only what that user can write), and replaces a
  link where a plugin or a dumped file goes. Otherwise a server that is
  taken over could have root hand it the configuration, or overwrite a file
  of the product, at the next start. A `/data/dbms` that is a link on
  purpose must name a folder the server's user already owns.
- Neo4j's Dockerfile names its base images by tag, so a rebuild takes
  whatever the registry serves that day. DozerDB's names each with its
  digest, and its build refuses a base named by tag alone, so the same source
  builds on the same bases.
- Neo4j's image keeps Neo4j's Bolt shutdown quiet period of 5 s, which the
  Bolt server waits twice, so `docker stop` with its default 10 s grace kills
  the server (exit code 137) after the databases have stopped but before it
  logs `Stopped.`. DozerDB's image sets
  `internal.dbms.bolt.netty_server_shutdown_quiet_period=0` unless
  you set it, so the same stop completes and exits with code 0 (see
  "Stopping the container").
- DozerDB removes set-user-ID and set-group-ID bits from the image; the server
  never needs them.
- Neo4j's image lets any user ID install `NEO4J_PLUGINS` into its
  world-writable plugins folder. DozerDB's image installs them as root, or, for
  a server that does not run as root, only into a mounted `/plugins` folder that
  user can write; otherwise it refuses to start and says so. A server that can
  write its own code folder could replace it.
- Neo4j's image starts the server with the default umask (`0022`), so the
  files it creates in bind-mounted folders (logs, dumps, metrics) are readable
  by every user of the host (`644`). DozerDB's does the same by default. With
  the hardened profile it starts the server with umask `0027`: they are `640`
  (directories `750`), readable by their owner and group only, because logs,
  dumps and metrics describe the data and the users of the database (see
  "Hardened profile" for how to read them on the host). A different umask
  can be set in an `EXTENSION_SCRIPT`, in either profile (it runs after the
  initial password is set and before the server starts).
- Neo4j's image has no hardened profile. With `dbms.security.hardened=true`,
  DozerDB's refuses a symbolic link or a multi-link file among the
  configuration files of `/var/lib/neo4j/conf`, which Neo4j's image and
  DozerDB's default accept, because a root start writes through them.
- Neo4j's image copies every regular file of a mounted `/conf` and of its
  sub-folders into one folder and skips symbolic links, so a file of a
  sub-folder can replace the top-level `neo4j.conf` and a broken link goes
  unnoticed. DozerDB's default does the same. With the hardened profile it
  keeps the tree, follows links with the rights of the server's user, leaves
  out the secret files and stops the start on an entry it cannot read as the
  server would, as it does for a `NEO4J_CONF` folder: a configuration that
  silently loses or swaps a file could leave out TLS or the identity
  provider. A `/conf` layout that relies on the flat copy (settings kept in
  a sub-folder's `neo4j.conf`) must move them to the top level.
- With Neo4j's image the server reads a `NEO4J_CONF` folder itself, while the
  entrypoint writes the image's defaults and the `NEO4J_*` settings into
  `/var/lib/neo4j/conf`, which that server then does not read. DozerDB copies
  the folder's tree and adds them to the copy, as files of one setting each
  when `neo4j.conf` is such a directory, so a setting given as a variable
  takes effect with `NEO4J_CONF` too (with Neo4j's Helm chart among others),
  and the folder is never written.
- Neo4j's image turns every `NEO4J_*` variable into a setting, Kubernetes
  service links included, and its server refuses the unknown setting names
  they make (`PORT`, `SERVICE.HOST`). With Neo4j's Helm chart those settings
  go to a file that server does not read. DozerDB ignores a variable with no
  lower-case letter in its name, so a service link never stops the start.
- Neo4j's server reads a `NEO4J_CONF` folder as `neo4j`. DozerDB's
  entrypoint copies it with the same rights rather than as root, so a link
  in a folder the server's user can write cannot bring a file only root can
  read into the configuration that user owns; such a file stops the start.
- Neo4j's server skips a broken link or a special file in a `neo4j.conf`
  directory and starts without that setting. DozerDB stops the start, with
  the name in the log, on a broken link, a special file or an entry the
  container's user cannot read anywhere in a `NEO4J_CONF` tree outside its
  `..` entries, and on a setting it would write as a file the server does
  not read. Starting without some of the settings could leave out the
  hardened profile, TLS or the identity provider, with nothing but a log
  line to show for it.
- Neo4j's image copies a mounted `/conf` and starts the server even when a
  file of it cannot be copied, for example one the container's `--user`
  cannot read, so the server starts without those settings. DozerDB's copies
  `/conf` the same way, but a file that cannot be copied stops the start.
- Neo4j's image keeps the modes and owners of the `/conf` files in its
  configuration. With `--user`, where that image's folders are
  world-writable, a file mounted with mode `644` stays readable by every user
  of the container; started as root, only the configuration folder's own
  mode keeps other users out. DozerDB's closes every file of the
  configuration to other users (`640` for root and the `neo4j` group started
  as root, `600` for the server's user with `--user`), as it does its own,
  since it can hold secret settings.
- Neo4j's image reads the initial password from `NEO4J_AUTH` onto the command
  line of `neo4j-admin`, prints an invalid `NEO4J_AUTH` value and prints
  secret-file values with `NEO4J_DEBUG`. DozerDB's does none of these.
