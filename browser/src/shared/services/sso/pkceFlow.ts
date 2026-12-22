/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

/**
 * Browser single sign-on: OAuth 2.0 Authorization Code with S256 PKCE, as a public client without a secret.
 *
 * One sign-in transaction at a time is kept in session storage between the redirect and the callback. It
 * holds the state, nonce and verifier and the provider, issuer, client, endpoints, redirect URI and Bolt
 * host it was started for, never a token. The callback must match all of them, arrive within ten minutes
 * and is accepted once: the transaction is removed before it is checked. The authorization response comes
 * in the URL fragment, so the code never reaches the database's HTTP server, and is removed from the
 * address bar and history at page start. The database credential is the access token; an ID token is only
 * validated (issuer, audience, expiry, nonce) for the signed-in name shown in Browser.
 */
import { authLog } from 'neo4j-client-sso'

import type { SSOProvider } from 'shared/modules/connections/connectionsDuck'
import {
  SsoError,
  SsoNetwork,
  bearerAccessToken,
  errorCode,
  jwtClaims,
  mayPresentBearer,
  postForm,
  setSsoSession
} from './ssoSession'

export const SSO_TRANSACTION_KEY = 'dozerdb.sso.transaction'
export const MAX_FLOW_AGE_MS = 10 * 60 * 1000
const CLOCK_SKEW_S = 60

export type SsoEnvironment = SsoNetwork & {
  location: { href: string }
  sessionStorage: Storage
  crypto: Crypto
  now: () => number
  navigate: (url: string) => void
  replaceUrl: (url: string) => void
}

export function browserEnvironment(): SsoEnvironment {
  return {
    location: window.location,
    sessionStorage: window.sessionStorage,
    crypto: window.crypto,
    now: () => Date.now(),
    navigate: url => window.location.assign(url),
    replaceUrl: url =>
      window.history.replaceState(window.history.state, '', url),
    fetch: (...args) => window.fetch(...args)
  }
}

type Transaction = {
  state: string
  nonce: string
  verifier: string
  providerId: string
  issuer: string
  clientId: string
  scope: string
  redirectUri: string
  tokenEndpoint: string
  tokenParams: Record<string, string>
  binding: string
  principal: string
  principalToken: string
  boltHost: string
  createdAt: number
}

// The server applies the same lists and loopback rule before discovery (core BrowserParameters.java);
// scripts/tests/test_browser_sso_parameters.py checks that the two copies match.
const SECRETS = ['client_secret', 'client_assertion', 'client_assertion_type']
// Parameters each sign-in sets itself. A provider value for one of them is ignored, as Browser always did for
// the redirect URI, state and challenge; only values that would change the flow itself are refused.
const AUTHORIZATION_OWNED = [
  'redirect_uri',
  'state',
  'nonce',
  'code_challenge',
  'code_challenge_method',
  'response_mode',
  'request',
  'request_uri'
]
// auth_params may not replace the client or response type of params either.
const EXTRA_AUTHORIZATION_OWNED = [
  ...AUTHORIZATION_OWNED,
  'client_id',
  'response_type'
]
const TOKEN_OWNED = [
  'grant_type',
  'code',
  'code_verifier',
  'redirect_uri',
  'client_id',
  'refresh_token'
]

function checkedMap(
  name: string,
  value: unknown,
  owned: string[]
): Record<string, string> {
  const map: Record<string, string> = {}
  if (value === undefined || value === null) return map
  if (typeof value !== 'object' || Array.isArray(value))
    throw new SsoError(`The provider's ${name} are malformed.`)
  for (const [key, entry] of Object.entries(value as Record<string, unknown>)) {
    if (SECRETS.includes(key))
      throw new SsoError(
        `The provider's ${name} contain ${key}; Browser is a public client and never holds a secret.`
      )
    if (typeof entry !== 'string')
      throw new SsoError(`The provider's ${name} are malformed.`)
    if (key === 'response_type' && entry !== 'code')
      throw new SsoError(
        'Browser supports response_type=code (Authorization Code with S256 PKCE) only.'
      )
    if (key === 'code_challenge_method' && entry !== 'S256')
      throw new SsoError(
        'Browser supports the S256 code challenge method only.'
      )
    if (owned.includes(key)) {
      authLog(
        `Ignoring ${key} in the provider's ${name}: Browser sets it for each sign-in.`
      )
      continue
    }
    map[key] = entry
  }
  return map
}

const LOOPBACK = /^(localhost|127(\.\d{1,3}){3}|\[::1\])$/i

/** An https URL, or plain http to this machine (a development identity provider). */
function https(name: string, value: unknown): string {
  if (typeof value !== 'string')
    throw new SsoError(`The provider has no ${name}.`)
  let url: URL
  try {
    url = new URL(value)
  } catch {
    throw new SsoError(`The provider's ${name} is not a URL.`)
  }
  const secure =
    url.protocol === 'https:' ||
    (url.protocol === 'http:' && LOOPBACK.test(url.hostname))
  if (!secure || url.username || url.password || url.hash)
    throw new SsoError(
      `The provider's ${name} must be an https URL (plain http only on this machine).`
    )
  return url.href
}

/** The endpoint as https() accepts it, or null when it would be refused. */
function endpointOrNull(name: string, value: unknown): string | null {
  try {
    return https(name, value)
  } catch {
    return null
  }
}

function randomText(crypto: Crypto): string {
  return base64url(crypto.getRandomValues(new Uint8Array(32)))
}

function base64url(bytes: Uint8Array): string {
  return btoa(String.fromCharCode(...Array.from(bytes)))
    .replace(/\+/g, '-')
    .replace(/\//g, '_')
    .replace(/=+$/, '')
}

async function endpoints(
  provider: SSOProvider,
  issuer: string,
  network: SsoNetwork
): Promise<{ authorization: string; token: string; binding: string }> {
  if (provider.auth_endpoint && provider.token_endpoint) {
    const token = https('token endpoint', provider.token_endpoint)
    return {
      authorization: https('authorization endpoint', provider.auth_endpoint),
      token,
      binding: token
    }
  }
  const discovery = https(
    'discovery document',
    provider.well_known_discovery_uri
  )
  let document: Record<string, unknown>
  try {
    const response = await network.fetch(discovery, {
      headers: { Accept: 'application/json' },
      credentials: 'omit',
      cache: 'no-store'
    })
    if (!response.ok) throw new Error()
    document = await response.json()
  } catch {
    throw new SsoError("The provider's discovery document could not be read.")
  }
  if (!document || document.issuer !== issuer)
    throw new SsoError(
      "The provider's discovery document names another issuer; single sign-on was not started."
    )
  return {
    authorization: https(
      'authorization endpoint',
      provider.auth_endpoint ?? document.authorization_endpoint
    ),
    token: https(
      'token endpoint',
      provider.token_endpoint ?? document.token_endpoint
    ),
    binding: discovery
  }
}

/** Starts a sign-in with the provider and redirects to its authorization endpoint. */
export async function beginSsoLogin(
  provider: SSOProvider,
  boltHost: string,
  env: SsoEnvironment = browserEnvironment()
): Promise<void> {
  if (!env.crypto?.subtle)
    throw new SsoError('Single sign-on needs a secure (HTTPS) Browser page.')
  const flow = String(provider.auth_flow ?? '').toLowerCase()
  if (flow !== 'pkce')
    throw new SsoError(
      `The provider uses the ${flow || 'unknown'} flow, which Browser does not support. Configure the server's provider and the identity provider for Authorization Code with S256 PKCE (auth_flow=pkce).`
    )
  const config = (provider.config ?? {}) as Record<string, string | undefined>
  if ((config.code_challenge_method ?? 'S256') !== 'S256')
    throw new SsoError('Browser supports the S256 code challenge method only.')
  if ((config.token_type_authentication ?? 'access_token') !== 'access_token')
    throw new SsoError(
      'Database credentials must be an access_token; ID-token database credentials are unsupported.'
    )
  if (typeof provider.issuer !== 'string' || !provider.issuer)
    throw new SsoError(
      "The server's provider discovery has no issuer, which Browser needs to validate the sign-in."
    )
  const params = checkedMap('params', provider.params, AUTHORIZATION_OWNED)
  const authParams = checkedMap(
    'auth_params',
    provider.auth_params,
    EXTRA_AUTHORIZATION_OWNED
  )
  const tokenParams = checkedMap(
    'token_params',
    provider.token_params,
    TOKEN_OWNED
  )
  if (!params.client_id) throw new SsoError('The provider has no client_id.')
  const { authorization, token, binding } = await endpoints(
    provider,
    provider.issuer,
    env
  )
  const page = new URL(env.location.href)
  const transaction: Transaction = {
    state: randomText(env.crypto),
    nonce: randomText(env.crypto),
    verifier: randomText(env.crypto),
    providerId: provider.id,
    issuer: provider.issuer,
    clientId: params.client_id,
    scope: params.scope ?? 'openid',
    // The redirect URI shape that existing identity provider registrations for Browser expect.
    redirectUri: `${page.origin}${
      page.pathname.length > 1 ? page.pathname : ''
    }?idp_id=${encodeURIComponent(provider.id)}&auth_flow_step=redirect_uri`,
    tokenEndpoint: token,
    tokenParams,
    binding,
    principal: config.principal ?? 'email',
    principalToken: config.token_type_principal ?? 'access_token',
    boltHost,
    createdAt: env.now()
  }
  const challenge = base64url(
    new Uint8Array(
      await env.crypto.subtle.digest(
        'SHA-256',
        new TextEncoder().encode(transaction.verifier)
      )
    )
  )
  const url = new URL(authorization)
  for (const [key, value] of Object.entries({ ...params, ...authParams }))
    url.searchParams.set(key, value)
  url.searchParams.set('client_id', transaction.clientId)
  url.searchParams.set('response_type', 'code')
  url.searchParams.set('scope', transaction.scope)
  url.searchParams.set('redirect_uri', transaction.redirectUri)
  url.searchParams.set('response_mode', 'fragment')
  url.searchParams.set('state', transaction.state)
  url.searchParams.set('nonce', transaction.nonce)
  url.searchParams.set('code_challenge', challenge)
  url.searchParams.set('code_challenge_method', 'S256')
  // A new sign-in replaces any earlier unfinished one.
  env.sessionStorage.setItem(SSO_TRANSACTION_KEY, JSON.stringify(transaction))
  env.navigate(url.href)
}

function readTransaction(env: SsoEnvironment): Transaction | null {
  try {
    const value = env.sessionStorage.getItem(SSO_TRANSACTION_KEY)
    return value ? JSON.parse(value) : null
  } catch {
    return null
  }
}

/** Removes a pending sign-in older than the flow's lifetime. */
function removeExpiredTransaction(env: SsoEnvironment): void {
  const transaction = readTransaction(env)
  if (transaction && env.now() - transaction.createdAt > MAX_FLOW_AGE_MS)
    env.sessionStorage.removeItem(SSO_TRANSACTION_KEY)
}

/** The Bolt host the pending sign-in was started for, if one is pending and fresh; an expired one is removed. */
export function pendingSsoBoltHost(
  env: SsoEnvironment = browserEnvironment()
): string | null {
  removeExpiredTransaction(env)
  return readTransaction(env)?.boltHost ?? null
}

let captured: Record<string, string> | null = null

/** At a page start that is not a callback, an expired pending sign-in is removed. Returns false (no callback). */
function dropExpiredTransaction(env: SsoEnvironment): false {
  removeExpiredTransaction(env)
  return false
}

// What an authorization response may add to the redirect URI, in its fragment or, from an identity provider
// that ignores response_mode=fragment, in its query.
const RESPONSE_KEYS = [
  'state',
  'code',
  'iss',
  'error',
  'error_description',
  'error_uri',
  'session_state'
]

/**
 * At page start: when the page is an authorization callback, keeps its parameters in memory and removes them
 * from the address bar and history before anything else reads the URL. Returns whether it was a callback.
 * A response in the query has also reached the server that serves Browser; it is accepted, through the same
 * checks, for identity providers that do not return a fragment.
 */
export function captureSsoCallback(
  env: SsoEnvironment = browserEnvironment()
): boolean {
  const url = new URL(env.location.href)
  const idp = url.searchParams.get('idp_id')
  if (!idp) return dropExpiredTransaction(env)
  const isResponse = (p: URLSearchParams) =>
    p.has('state') && (p.has('code') || p.has('error'))
  const fragment = new URLSearchParams(url.hash.replace(/^#/, ''))
  const response = isResponse(fragment)
    ? fragment
    : isResponse(url.searchParams)
      ? url.searchParams
      : null
  if (!response) return dropExpiredTransaction(env)
  const values: Record<string, string> = { idp_id: idp }
  for (const key of RESPONSE_KEYS) {
    const value = response.get(key)
    if (value !== null) values[key] = value
  }
  for (const key of ['idp_id', 'auth_flow_step', ...RESPONSE_KEYS])
    url.searchParams.delete(key)
  url.hash = ''
  env.replaceUrl(url.href)
  captured = values
  return true
}

export function hasSsoCallback(): boolean {
  return captured !== null
}

/** Drops a callback that will not be completed, and its pending sign-in, so that neither outlives this page. */
export function abandonSsoCallback(
  env: SsoEnvironment = browserEnvironment()
): void {
  captured = null
  env.sessionStorage.removeItem(SSO_TRANSACTION_KEY)
}

function audience(value: unknown): string[] {
  if (typeof value === 'string') return [value]
  if (Array.isArray(value) && value.every(v => typeof v === 'string'))
    return value
  return []
}

function validateIdToken(
  token: string,
  transaction: Transaction,
  now: number
): Record<string, unknown> {
  const claims = jwtClaims(token)
  if (claims.iss !== transaction.issuer)
    throw new SsoError('The ID token names another issuer.')
  const aud = audience(claims.aud)
  if (!aud.includes(transaction.clientId))
    throw new SsoError('The ID token is for another audience.')
  if (aud.length > 1 && claims.azp !== transaction.clientId)
    throw new SsoError(
      'The ID token has several audiences and no matching azp.'
    )
  if (claims.azp !== undefined && claims.azp !== transaction.clientId)
    throw new SsoError('The ID token azp names another client.')
  if (typeof claims.exp !== 'number' || claims.exp * 1000 <= now)
    throw new SsoError('The ID token has expired.')
  if (typeof claims.iat !== 'number' || claims.iat > now / 1000 + CLOCK_SKEW_S)
    throw new SsoError('The ID token was issued in the future.')
  if (claims.nonce !== transaction.nonce)
    throw new SsoError('The ID token nonce does not match the sign-in.')
  return claims
}

/**
 * Completes the captured callback: checks it against the pending transaction and the server's current
 * provider, exchanges the code and starts the in-memory session. Returns the name to show. `providersFor` gives
 * the current providers of the Bolt server the sign-in was started for, from that server's own discovery.
 */
export async function completeSsoLogin(
  providersFor: (startedFor: string) => SSOProvider[],
  env: SsoEnvironment = browserEnvironment()
): Promise<{ username: string; providerId: string; boltHost: string }> {
  const callback = captured
  captured = null
  const transaction = readTransaction(env)
  env.sessionStorage.removeItem(SSO_TRANSACTION_KEY)
  if (!callback) throw new SsoError('There is no single sign-on callback.')
  if (!transaction)
    throw new SsoError(
      'Single sign-on failed: no sign-in in progress (it was already used or never started).'
    )
  if (callback.state !== transaction.state)
    throw new SsoError(
      'Single sign-on failed: the state does not match the sign-in.'
    )
  if (env.now() - transaction.createdAt > MAX_FLOW_AGE_MS)
    throw new SsoError(
      'Single sign-on failed: the sign-in expired; start it again.'
    )
  if (callback.error)
    throw new SsoError(`Single sign-on failed: ${errorCode(callback.error)}.`)
  if (callback.idp_id !== transaction.providerId)
    throw new SsoError(
      'Single sign-on failed: the callback is for another provider.'
    )
  if (callback.iss !== undefined && callback.iss !== transaction.issuer)
    throw new SsoError(
      'Single sign-on failed: the response came from another provider issuer.'
    )
  const provider = providersFor(transaction.boltHost).find(
    p => p.id === transaction.providerId
  )
  const current =
    provider &&
    (provider.token_endpoint
      ? endpointOrNull('token endpoint', provider.token_endpoint)
      : provider.well_known_discovery_uri)
  if (
    !provider ||
    provider.issuer !== transaction.issuer ||
    provider.params?.client_id !== transaction.clientId ||
    current !== transaction.binding
  )
    throw new SsoError(
      "Single sign-on failed: the server's provider changed since the sign-in started."
    )
  if (!callback.code)
    throw new SsoError('Single sign-on failed: no authorization code.')
  const { ok, body } = await postForm(env, transaction.tokenEndpoint, {
    ...transaction.tokenParams,
    grant_type: 'authorization_code',
    code: callback.code,
    redirect_uri: transaction.redirectUri,
    client_id: transaction.clientId,
    code_verifier: transaction.verifier
  })
  if (!ok)
    throw new SsoError(`Single sign-on failed: ${errorCode(body.error)}.`)
  const accessToken = bearerAccessToken(body)
  const accessClaims = jwtClaims(accessToken)
  let idClaims: Record<string, unknown> | null = null
  if (typeof body.id_token === 'string')
    idClaims = validateIdToken(body.id_token, transaction, env.now())
  else if (transaction.scope.split(' ').includes('openid'))
    throw new SsoError(
      'Single sign-on failed: the provider returned no ID token.'
    )
  if (typeof accessClaims.sub !== 'string')
    throw new SsoError('The access token has no subject.')
  const display =
    transaction.principalToken === 'id_token' ? idClaims : accessClaims
  if (!display)
    throw new SsoError(
      'Single sign-on failed: no ID token for the signed-in name.'
    )
  const name = [
    display[transaction.principal],
    display.email,
    display.sub
  ].find(v => typeof v === 'string' && v.length > 0) as string
  setSsoSession({
    accessToken,
    refreshToken:
      typeof body.refresh_token === 'string' ? body.refresh_token : undefined,
    providerId: transaction.providerId,
    issuer: transaction.issuer,
    clientId: transaction.clientId,
    tokenEndpoint: transaction.tokenEndpoint,
    tokenParams: transaction.tokenParams,
    subject: accessClaims.sub,
    username: name,
    boltHost: transaction.boltHost
  })
  return {
    username: name,
    providerId: transaction.providerId,
    boltHost: transaction.boltHost
  }
}

/**
 * Whether a Bolt URL names the server that served this Browser page: the host and port that the hosting server's
 * own discovery advertises (`hostingBoltServer`, null when there is none), and not a weaker (unencrypted)
 * connection to it than the advertised one. A sign-in for any other server is started only by the user, on the
 * connect form that shows its address.
 */
export function isHostingServer(
  hostingBoltServer: string | null,
  boltHost: unknown
): boolean {
  return mayPresentBearer(hostingBoltServer, boltHost)
}

/** The provider id of an automatic sign-in requested with ?sso_redirect=<id>, removed from the address bar. */
export function takeSsoAutoRedirect(
  env: SsoEnvironment = browserEnvironment()
): string | null {
  const url = new URL(env.location.href)
  const id = url.searchParams.get('sso_redirect')
  if (!id) return null
  url.searchParams.delete('sso_redirect')
  env.replaceUrl(url.href)
  return id
}
