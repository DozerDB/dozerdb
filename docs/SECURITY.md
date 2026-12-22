# Security policy

## Supported versions

Security fixes are released for the current calendar release on `main` and for
the current long-term-support line (`lts/5.26`). Each fix is published as a new
DozerDB PATCH release of the affected line: `5.26.32-1.2.1` after
`5.26.32-1.2.0`.

## Reporting a vulnerability

Please do not open a public issue for a security problem. Report it privately
through GitHub's vulnerability reporting for this repository
(<https://github.com/DozerDB/dozerdb/security/advisories/new>). Include the
DozerDB version, how you run it and the steps to reproduce.

You will receive an acknowledgement, and a fix or mitigation is coordinated with
you before any public disclosure. Vulnerabilities in Neo4j itself should be
reported to Neo4j; DozerDB picks up the fixed Neo4j release in its next release,
named after the new Neo4j tag.

## Java runtime security updates

DozerDB runs on the Java runtime, and a vulnerability in the runtime is fixed by
updating the runtime. The Docker image carries its own (Eclipse Temurin 21); the
Unix and Windows archives and the plugin JAR run on the Java you install, which
you keep up to date yourself.

### CVE-2026-114938 (Java4Shell)

A memory corruption in the OpenJDK Base64 decoder on x86-64 processors with
AVX-512 VBMI, listed in the OpenJDK Vulnerability Advisory of 2026/11/17
(component hotspot/compiler, CVSS 3.1 base score 8.1; Java 17, 21, 25 and 27).
A database server decodes Base64 that a client sends before it has signed in
(the HTTP `Authorization` header, an OIDC access token over Bolt or HTTP), so
treat a server on an affected processor as reachable by this vulnerability from
the network.

| Java | Affected through the update listed in the advisory | Fixed runtime |
| --- | --- | --- |
| 21 | 21.0.13.0.3 | 21.0.13.1 (`jdk-21.0.13.1+2`) |
| 17 | 17.0.21.0.3 | 17.0.21.1 (`jdk-17.0.21.1+2`) |
| 25 | 25.0.5.0.3 | 25.0.5.1 (`jdk-25.0.5.1+2`) |
| 27 | 27.0.1.0.3 | Use a vendor build that includes the fix. |

The named builds are Eclipse Temurin. Other distributions use their own
build numbers. Choose a release that your vendor identifies as fixed for
CVE-2026-114938. [Oracle Java SE advisory](https://www.oracle.com/security-alerts/cspunov2026.html).

- **Unix and Windows archives, plugin JAR.** Update the Java that runs the
  server to the fixed release of its feature release or newer: at least
  21.0.13.1 for Java 21 and at least 17.0.21.1 for Java 17. `java -version`
  shows the runtime `JAVA_HOME` or `PATH` selects; restart the server after
  the update.
- **Docker image.** LTS images published through `5.26.33-1.2.1`
  predate the fix. Upgrade to `5.26.35-2.0.0` or a later release, whose
  image carries Temurin 21.0.13.1+2. Check an image's
  runtime with `docker run --rm --entrypoint java <image> -version`.

The advisory names no workaround. Public reports of this issue name the JVM
option `-XX:-UseBASE64Intrinsics`, which turns off the processor-specific
Base64 code, at some cost in Base64 throughput; DozerDB has not verified that
it closes the vulnerability. It is a temporary fallback until the runtime is
updated, not a replacement for the update:

- archives and plugin: add the line
  `server.jvm.additional=-XX:-UseBASE64Intrinsics` to `conf/neo4j.conf` and
  restart;
- Docker: start the container with
  `--env NEO4J_server_jvm_additional=-XX:-UseBASE64Intrinsics`, which adds
  the option to the image's own JVM options. If you already set
  `NEO4J_server_jvm_additional`, combine the option with your existing value
  instead of replacing it.

Remove the option once the runtime is at the fixed release.
