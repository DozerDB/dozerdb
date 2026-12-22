# No telemetry

DozerDB does not report anything about you, your data or how you use it, to
Neo4j, to DozerDB or to anybody else. The server and DozerDB Browser contact
only what you configure or ask for, apart from an announcement on your local
network that is [described below](#the-announcement-on-your-local-network).

## Differences from Neo4j

- **Neo4j's usage report.** Neo4j sends a report about each server once a
  day: among other things its store ID, version, memory and processors, and
  the number of nodes, relationships and labels. DozerDB sets
  `dbms.usage_report.enabled` to `false` when the configuration does not set
  it. With an explicit `true` the server sends Neo4j's report and logs a
  warning.
- **Consent for clients.** `client.allow_telemetry`, which tells clients that
  they may report, is `false` unless the configuration sets it. DozerDB
  Browser does not report whatever it says.
- **DozerDB Browser.** The crash reports, usage statistics and feedback widget
  of Neo4j Browser are removed, not switched off, so there is no setting for
  them. The fonts come from your server.
- **Browser's security policy.** The default of
  `dbms.security.http_static_content_security_policy_header` lets Browser's
  pages load scripts, styles and fonts from your server only.
- **Fleet management.** Neo4j's connector to its Aura console is off; see
  [secure connectors](secure-connectors.md#differences-from-neo4j).

## What contacts another host when you ask for it

- `LOAD CSV`, and procedures of plugins you install, read the addresses in
  your queries.
- An identity provider that you configure for single sign-on.
- A link you click in Browser. "Send Feedback" opens DozerDB's feedback site.
  The hosted Browser card opens Neo4j's website and passes it your database's
  address and name.
- A guide that you open with `:play` or `:guide` and its address, or with a name
  that is not a built-in guide: Browser then asks the hosts in
  `browser.remote_content_hostname_whitelist` for it, by default Neo4j's guide
  site. Set the list to `localhost` to keep such names from leaving your
  machine.
- Browser Sync, a Neo4j service that stores your saved scripts, once you agree
  to it and sign in.
- `neo4j-admin database upload`, which copies a database to Neo4j Aura.
- The Docker image downloads the plugins you name in `NEO4J_PLUGINS`.

## The announcement on your local network

The server announces itself on the local network: `server.fleet_discovery.enabled`
is `true` by default, as in Neo4j, and broadcasts the server's ID, version,
edition and Bolt address about every 30 seconds. The broadcast does not leave
your network. Set it to `false` to stop it.

## How it is checked

Before each release `scripts/outgoing-traffic-check.py` runs the server with a
name server that records every lookup, drives Browser with every outside
address leading to a recorder, and fails when either one asks for another host.
It also compares every host named in the files of the Docker image with a
reviewed list, `scripts/outgoing-hosts.txt`, so a new one in a Neo4j version is
looked at before DozerDB ships it. The check does not see a connection that the
server makes to a bare IP address, or what a plugin you install does.

This page is about DozerDB's distributions, its Docker image and the plugin. A
Java program that embeds Neo4j with Neo4j's own builder runs Neo4j with Neo4j's
defaults.
