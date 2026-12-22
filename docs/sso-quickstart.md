# Try single sign-on with Keycloak

A Compose file and a realm file start Keycloak and DozerDB on your machine, connected to each
other, so you can sign in to DozerDB Browser through an identity provider and
see how its groups become database roles. You need Docker with the Compose
plugin; nothing has to be configured first.

> This is a demo, not a deployment. Its passwords are public and its
> certificate is made on your machine, so it publishes its ports on
> `127.0.0.1` only. See [From the demo to your own setup](#from-the-demo-to-your-own-setup).

## Start it

Clone the repository, or download its `docker/keycloak-sso` directory, and start
the demo there:

```sh
git clone --depth 1 --branch lts/5.26 https://github.com/DozerDB/dozerdb.git
cd dozerdb/docker/keycloak-sso
docker compose up --wait
```

The directory holds two files:

- [`docker-compose.yml`](../docker/keycloak-sso/docker-compose.yml): the two
  servers and DozerDB's single sign-on settings.
- [`realm-config/dozerdb-realm.json`](../docker/keycloak-sso/realm-config/dozerdb-realm.json):
  the Keycloak realm, with a default group and user for each DozerDB role and
  the client for DozerDB Browser. Keycloak imports it on its first start.

The command returns when both servers are ready, usually within two minutes
after the images are downloaded.

## Sign in

1. Open <http://localhost:7474>, exactly this address: Keycloak sends you back
   only to an address it knows.
2. Choose **Single Sign On** as the authentication type and click **Keycloak**.
3. Your browser warns that it does not trust the certificate of
   `https://127.0.0.1:8443`. That is expected, because the demo made the
   certificate itself. Accept it for this site ("Advanced", then "Proceed" or
   "Accept the Risk and Continue"). A private window asks again, and your
   browser may do so later.
4. Sign in to Keycloak as one of these users, each with the password
   `demo-password`:

| User | Keycloak group | DozerDB role | What it may do |
| --- | --- | --- | --- |
| `demo-admin` | `/dozerdb-admins` | `admin` | Everything, users, roles and databases included |
| `demo-architect` | `/dozerdb-architects` | `architect` | Read and write data, manage indexes and constraints |
| `demo-writer` | `/dozerdb-writers` | `publisher` | Read and write data |
| `demo-editor` | `/dozerdb-editors` | `editor` | Read and write data, but add no new labels, relationship types or property names |
| `demo-reader` | `/dozerdb-readers` | `reader` | Read data |

DozerDB's own user `neo4j` signs in beside them, with the authentication type
**Username / Password** and the same password.

## See the roles at work

As `demo-admin` or `demo-writer`, create some data:

```cypher
CREATE (:Person {name: 'Ada'})-[:KNOWS]->(:Person {name: 'Grace'})
```

Sign in as `demo-reader`. This works:

```cypher
MATCH (p:Person) RETURN p
```

and this is refused with `Neo.ClientError.Security.Forbidden`:

```cypher
CREATE (:Person {name: 'Alan'})
```

To change users, run `:server disconnect` in Browser. That ends the database
session, but you stay signed in at Keycloak, so the next click on **Keycloak**
returns the same user. To sign in as someone else, sign out at
<https://127.0.0.1:8443/realms/dozerdb/account> or use a private window.

To change who may do what, open Keycloak's administration console at
<https://127.0.0.1:8443> (user `admin`, password `demo-password`), select the
realm `dozerdb`, and move a user to another group. The new role applies from
the user's next access token: at the next sign-in, or within five minutes in a
session that is already open.

## Stop it

```sh
docker compose down             # keeps the graph data and the certificate
docker compose down --volumes   # removes everything
```

Changes made in Keycloak's console last until `docker compose down`; the next
start imports the realm file again.

## Change the groups, users and roles

Edit `realm-config/dozerdb-realm.json`, then run `docker compose down` and
`docker compose up --wait`; the graph data stays. A new group also needs a role
in DozerDB: add it to the `authorization_group__to__role__mapping` line of
`docker-compose.yml`, as `/group-name=role`. A group that is not listed there
gives no role.

## If something does not work

- **A port is already in use.** Run `docker compose down`, set
  `DOZERDB_HTTP_PORT` (7474), `DOZERDB_BOLT_PORT` (7687) or `KEYCLOAK_PORT`
  (8443) in a file named `.env` beside `docker-compose.yml`, for example with
  the line `KEYCLOAK_PORT=9443`, and start again. Use the new port in the
  addresses above.
- **Keycloak says "Invalid parameter: redirect_uri".** The page was opened
  under another address than `http://localhost:7474`, such as `127.0.0.1`.
- **Browser returns from Keycloak and reports that the sign-in failed.** The
  browser does not accept the certificate for requests in the background. Open
  <https://127.0.0.1:8443>, accept it, and sign in again.
- **Anything else.** `docker compose logs keycloak dozerdb` shows both servers'
  logs. DozerDB writes each sign-in and its reason for refusing one to its
  [security log](security-audit.md):
  `docker compose exec dozerdb cat /logs/security.log`.

Do not add the demo's certificate authority to your system's trust store.
Accepting the warning is enough and affects this one address.

The demo uses `127.0.0.1` for Keycloak on purpose. Keycloak tells browsers to
use HTTPS only for its host name. On `localhost` that would cover every port,
DozerDB's plain HTTP port included, as soon as a browser trusts Keycloak's
certificate. An identity provider of your own on `localhost` works too.

To run other images, set `DOZERDB_IMAGE` or `KEYCLOAK_IMAGE`. DozerDB supports
single sign-on from version 2.0.0.

## How the pieces fit

- Browser sends you to Keycloak and receives an access token with the
  Authorization Code flow and S256 PKCE. Its Keycloak client is public and has
  no secret.
- Browser gives DozerDB that token. DozerDB checks its signature, issuer,
  audience and lifetime, reads the user name from `preferred_username` and the
  groups from `groups`, and maps the groups to roles.
- The issuer is `https://127.0.0.1:8443/realms/dozerdb`, the address your
  browser uses. DozerDB cannot reach that address from inside its container and
  does not need to: it compares the issuer as text and fetches Keycloak's keys
  from `https://keycloak:8443`, over TLS verified with the demo's certificate
  authority.

Every setting is commented in the Compose file. The reference is
[OIDC authentication](oidc-authentication.md).

## From the demo to your own setup

Keep the structure and replace what belongs to the demo:

- **Host names and certificates.** Give Keycloak and DozerDB real host names
  and certificates that browsers trust, from your organisation or from a public
  authority such as Let's Encrypt. Set `issuer`, `jwks_uri`, `auth_endpoint`
  and `token_endpoint` to Keycloak's host name, and remove `ca_bundle` when a
  public authority signed its certificate. Serve Browser over HTTPS and Bolt
  over TLS ([secure connectors](secure-connectors.md)): Browser signs in from a
  plain HTTP page only on the local machine.
- **Keycloak client.** Set its redirect URI and web origin to Browser's new
  address. The form of the redirect URI is in
  [Browser single sign-on](oidc-authentication.md#browser-single-sign-on).
- **Accounts.** Use your own users, groups and
  `authorization.group_to_role_mapping`, and new passwords for `neo4j` and
  Keycloak's `admin`, passed as secrets
  ([secrets](docker-security.md#secrets)).
- **Keycloak's database.** The demo keeps it inside the container. Follow
  Keycloak's production guide.
