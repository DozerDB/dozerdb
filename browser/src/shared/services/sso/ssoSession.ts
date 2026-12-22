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
 * The signed-in single sign-on session. Its tokens live in this module's memory only: never in a connection
 * definition, local storage or session storage, whatever the server edition reports. A page reload therefore
 * needs a new sign-in. Clearing the session (disconnect) also invalidates any renewal still in flight, so a
 * late response cannot bring a disconnected session back.
 */
import { isSecureBoltScheme } from 'services/boltscheme.utils'

/** A failure whose message is safe to show and log: it never carries a token, code or provider text. */
export class SsoError extends Error {
  constructor(message: string) {
    super(message)
    this.name = 'SsoError'
  }
}

/** A renewal overtaken by the end or replacement of its session: it changed nothing. */
export class SsoSessionEnded extends SsoError {
  constructor() {
    super('The single sign-on session ended during renewal.')
    this.name = 'SsoSessionEnded'
  }
}

export type SsoNetwork = { fetch: typeof fetch }

export type SsoSessionData = {
  accessToken: string
  refreshToken?: string
  providerId: string
  issuer: string
  clientId: string
  tokenEndpoint: string
  tokenParams: Record<string, string>
  subject: string
  username: string
  boltHost: string
}

let session: SsoSessionData | null = null
let generation = 0
let inflight: Promise<{ username: string }> | null = null

export function setSsoSession(data: SsoSessionData): void {
  generation++
  inflight = null
  session = data
}

export function clearSsoSession(): void {
  generation++
  inflight = null
  session = null
}

export function hasSsoSession(): boolean {
  return session !== null
}

export function ssoSessionUsername(): string | null {
  return session?.username ?? null
}

/**
 * Identifies the current sign-in: it changes whenever a session is set or cleared, never on renewal. Work started
 * for one sign-in checks it before acting, so that it never acts for a later one.
 */
export function ssoSessionGeneration(): number {
  return generation
}

/** The host of the current session's identity provider, for telling the user where they are still signed in. */
export function ssoSessionIdentityProvider(): string | null {
  if (!session) return null
  try {
    return new URL(session.issuer).host || null
  } catch {
    return null
  }
}

/** The database credential and the one Bolt server it was obtained for. */
export type SsoBearer = { token: string; realm: string; boltHost: string }

/** The database credential: the access token as a bearer, dispatched explicitly to its provider realm. */
export function getSsoAuthToken(): SsoBearer | null {
  return session
    ? {
        token: session.accessToken,
        realm: session.providerId,
        boltHost: session.boltHost
      }
    : null
}

/** Host name (lower case) and port of a Bolt URL in any scheme; the port defaults to 7687. */
export function boltServer(url: string): { host: string; port: string } | null {
  const rest = url.trim().replace(/^[A-Za-z][A-Za-z0-9+.-]*:\/\//, '')
  if (!rest) return null
  try {
    // A scheme without a default port, so that every explicit port is kept as written.
    const parsed = new URL(`bolt://${rest}`)
    if (!parsed.hostname) return null
    return { host: parsed.hostname.toLowerCase(), port: parsed.port || '7687' }
  } catch {
    return null
  }
}

/** Whether two Bolt URLs name the same server, whatever their scheme. */
export function sameBoltServer(a: unknown, b: unknown): boolean {
  if (typeof a !== 'string' || typeof b !== 'string') return false
  const first = boltServer(a)
  const second = boltServer(b)
  return (
    !!first &&
    !!second &&
    first.host === second.host &&
    first.port === second.port
  )
}

/** Whether a Bolt URL's scheme encrypts the connection (+s or +ssc), in any letter case. */
export function encryptedBolt(url: string): boolean {
  return isSecureBoltScheme(url.trim().toLowerCase())
}

/**
 * Whether a credential entered for one Bolt URL may be used on a connection to another: the same host and port,
 * and the same encryption (a password entered for an encrypted connection never travels in clear text, and one
 * entered for a plain connection is not presented elsewhere either).
 */
export function sameCredentialServer(
  enteredFor: unknown,
  target: unknown
): boolean {
  return (
    typeof enteredFor === 'string' &&
    typeof target === 'string' &&
    sameBoltServer(enteredFor, target) &&
    encryptedBolt(enteredFor) === encryptedBolt(target)
  )
}

/**
 * A key that two Bolt URLs share exactly when they name the same credential server (host, port and encryption);
 * an unparsable URL keys as itself.
 */
export function credentialServerKey(url: string): string {
  const server = boltServer(url)
  return server
    ? `${server.host}|${server.port}|${encryptedBolt(url) ? 'encrypted' : 'plain'}`
    : `unparsed|${url}`
}

/**
 * Whether a bearer obtained for one Bolt URL may be presented on a connection to another: the same server, and
 * never in clear text when the sign-in was for an encrypted connection.
 */
export function mayPresentBearer(
  signedInFor: unknown,
  target: unknown
): boolean {
  return (
    typeof signedInFor === 'string' &&
    typeof target === 'string' &&
    sameBoltServer(signedInFor, target) &&
    (!encryptedBolt(signedInFor) || encryptedBolt(target))
  )
}

/** An OAuth error code or nothing; provider descriptions are never repeated. */
export function errorCode(value: unknown): string {
  return typeof value === 'string' && /^[A-Za-z0-9_.-]{1,64}$/.test(value)
    ? value
    : 'unknown_error'
}

/** The payload of a compact JWS, decoded without verification: for binding and display, never authority. */
export function jwtClaims(token: string): Record<string, unknown> {
  const parts = token.split('.')
  if (parts.length !== 3)
    throw new SsoError('The provider returned a malformed token.')
  try {
    const binary = atob(parts[1].replace(/-/g, '+').replace(/_/g, '/'))
    const text = decodeURIComponent(
      Array.from(
        binary,
        c => '%' + c.charCodeAt(0).toString(16).padStart(2, '0')
      ).join('')
    )
    const claims = JSON.parse(text)
    if (claims && typeof claims === 'object' && !Array.isArray(claims))
      return claims
  } catch {}
  throw new SsoError('The provider returned a malformed token.')
}

export async function postForm(
  network: SsoNetwork,
  url: string,
  form: Record<string, string>
): Promise<{ ok: boolean; body: Record<string, unknown> }> {
  let response: Response
  try {
    response = await network.fetch(url, {
      method: 'POST',
      headers: {
        Accept: 'application/json',
        'Content-Type': 'application/x-www-form-urlencoded'
      },
      credentials: 'omit',
      cache: 'no-store',
      body: new URLSearchParams(form).toString()
    })
  } catch {
    throw new SsoError('The identity provider could not be reached.')
  }
  let body: unknown
  try {
    body = await response.json()
  } catch {
    body = {}
  }
  return {
    ok: response.ok,
    body:
      body && typeof body === 'object' ? (body as Record<string, unknown>) : {}
  }
}

/** Checks a token response and returns its bearer access token. */
export function bearerAccessToken(body: Record<string, unknown>): string {
  if (
    typeof body.token_type !== 'string' ||
    body.token_type.toLowerCase() !== 'bearer' ||
    typeof body.access_token !== 'string' ||
    body.access_token.length === 0
  )
    throw new SsoError(
      'The identity provider did not return a bearer access token.'
    )
  return body.access_token
}

/**
 * Renews the access token with the refresh token. Concurrent callers share one request. The renewed token
 * must be for the same issuer and subject; anything else, or a renewal that fails or cannot be made, ends the
 * session. A renewal answered after the session was cleared or replaced changes nothing.
 */
export function refreshSsoSession(
  network: SsoNetwork = { fetch: (...a) => window.fetch(...a) }
): Promise<{ username: string }> {
  if (!session)
    return Promise.reject(
      new SsoError('There is no single sign-on session to renew.')
    )
  if (inflight) return inflight
  const current = session
  const started = generation
  if (!current.refreshToken) {
    clearSsoSession()
    return Promise.reject(
      new SsoError(
        'The single sign-on session cannot be renewed; sign in again.'
      )
    )
  }
  const renewal = (async () => {
    let reply: { ok: boolean; body: Record<string, unknown> }
    try {
      reply = await postForm(network, current.tokenEndpoint, {
        ...current.tokenParams,
        grant_type: 'refresh_token',
        refresh_token: current.refreshToken as string,
        client_id: current.clientId
      })
    } catch (unreachable) {
      if (started !== generation) throw new SsoSessionEnded()
      // A renewal that cannot be made ends the session like a refused one; it is never retried on its own.
      clearSsoSession()
      throw unreachable
    }
    const { ok, body } = reply
    if (started !== generation) throw new SsoSessionEnded()
    if (!ok) {
      clearSsoSession()
      throw new SsoError(
        `Single sign-on renewal failed: ${errorCode(body.error)}.`
      )
    }
    let accessToken: string
    let claims: Record<string, unknown>
    try {
      accessToken = bearerAccessToken(body)
      claims = jwtClaims(accessToken)
    } catch (failure) {
      clearSsoSession()
      throw failure
    }
    if (
      claims.sub !== current.subject ||
      (claims.iss !== undefined && claims.iss !== current.issuer)
    ) {
      clearSsoSession()
      throw new SsoError(
        'Single sign-on renewal returned another identity; the session has ended.'
      )
    }
    session = {
      ...current,
      accessToken,
      refreshToken:
        typeof body.refresh_token === 'string'
          ? body.refresh_token
          : current.refreshToken
    }
    return { username: current.username }
  })()
  inflight = renewal
  const settle = () => {
    if (inflight === renewal) inflight = null
  }
  renewal.then(settle, settle)
  return renewal
}
