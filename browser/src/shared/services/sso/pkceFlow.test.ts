/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
import { createHash } from 'crypto'
import { TextEncoder } from 'util'

import {
  SSO_TRANSACTION_KEY,
  SsoEnvironment,
  abandonSsoCallback,
  beginSsoLogin,
  captureSsoCallback,
  completeSsoLogin,
  hasSsoCallback,
  pendingSsoBoltHost
} from './pkceFlow'
import {
  SsoError,
  SsoSessionEnded,
  clearSsoSession,
  getSsoAuthToken,
  hasSsoSession,
  refreshSsoSession
} from './ssoSession'
import { SSOProvider } from 'shared/modules/connections/connectionsDuck'

const ISSUER = 'https://idp.test:8443/realms/dozer'
const ORIGIN = 'https://db.test:7473'
// The redirect URI shape that existing identity provider registrations for Browser use.
const REDIRECT = `${ORIGIN}/browser/?idp_id=oidc-fixture&auth_flow_step=redirect_uri`
const BOLT = 'neo4j+s://db.test:7687'

const provider = (overrides: Partial<SSOProvider> = {}): SSOProvider => ({
  id: 'oidc-fixture',
  name: 'Fixture SSO',
  auth_flow: 'pkce',
  issuer: ISSUER,
  auth_endpoint: `${ISSUER}/protocol/openid-connect/auth`,
  token_endpoint: `${ISSUER}/protocol/openid-connect/token`,
  params: {
    client_id: 'dozer-browser',
    response_type: 'code',
    scope: 'openid profile'
  },
  auth_params: { prompt: 'login' },
  config: {
    code_challenge_method: 'S256',
    token_type_authentication: 'access_token',
    token_type_principal: 'id_token',
    principal: 'preferred_username'
  },
  visible: true,
  ...overrides
})

// The runtime is Node 16 (webcrypto and base64url exist); the pinned Node typings predate them.
const webcrypto = (require('crypto') as { webcrypto: unknown }).webcrypto
const base64url = (data: Buffer) =>
  data
    .toString('base64')
    .replace(/\+/g, '-')
    .replace(/\//g, '_')
    .replace(/=+$/, '')
const b64 = (value: unknown) => base64url(Buffer.from(JSON.stringify(value)))
const jwt = (claims: Record<string, unknown>) =>
  `${b64({ alg: 'RS256', typ: 'JWT' })}.${b64(claims)}.c2lnbmF0dXJl`

type Fake = {
  env: SsoEnvironment
  navigated: string[]
  urls: string[]
  requests: { url: string; body: URLSearchParams }[]
  clock: { now: number }
  respond: (reply: (body: URLSearchParams) => unknown, status?: number) => void
}

function fake(): Fake {
  const navigated: string[] = []
  const urls: string[] = []
  const requests: { url: string; body: URLSearchParams }[] = []
  const clock = { now: Date.UTC(2026, 10, 13, 12) }
  let reply: (body: URLSearchParams) => unknown = () => ({})
  let status = 200
  const location = { href: `${ORIGIN}/browser/` }
  const env: SsoEnvironment = {
    location,
    sessionStorage: window.sessionStorage,
    crypto: webcrypto as unknown as Crypto,
    now: () => clock.now,
    navigate: url => navigated.push(url),
    replaceUrl: url => {
      urls.push(url)
      location.href = url
    },
    fetch: (async (url: string, init: RequestInit) => {
      const body = new URLSearchParams(String(init.body))
      requests.push({ url, body })
      return {
        ok: status >= 200 && status < 300,
        status,
        json: async () => reply(body)
      }
    }) as unknown as typeof fetch
  }
  return {
    env,
    navigated,
    urls,
    requests,
    clock,
    respond: (r, s = 200) => {
      reply = r
      status = s
    }
  }
}

const accessToken = (sub = 'subject-reader', extra = {}) =>
  jwt({ iss: ISSUER, sub, aud: 'dozerdb', typ: 'Bearer', ...extra })

function tokensFor(f: Fake, idClaims: Record<string, unknown> = {}) {
  return (body: URLSearchParams) => {
    const authorize = new URL(f.navigated[f.navigated.length - 1])
    return {
      token_type: 'Bearer',
      access_token: accessToken(),
      refresh_token: 'refresh-canary-1',
      expires_in: 120,
      id_token: jwt({
        iss: ISSUER,
        aud: 'dozer-browser',
        sub: 'subject-reader',
        preferred_username: 'external_reader',
        exp: Math.floor(f.clock.now / 1000) + 300,
        iat: Math.floor(f.clock.now / 1000),
        nonce: authorize.searchParams.get('nonce'),
        ...idClaims
      }),
      _verifier: body.get('code_verifier')
    }
  }
}

async function signIn(f: Fake, p = provider()) {
  await beginSsoLogin(p, BOLT, f.env)
  return new URL(f.navigated[f.navigated.length - 1])
}

function returnTo(
  f: Fake,
  authorize: URL,
  overrides: Record<string, string> = {},
  idp = 'oidc-fixture'
) {
  const fragment = new URLSearchParams({
    state: authorize.searchParams.get('state') || '',
    code: 'authorization-code-canary',
    iss: ISSUER,
    ...overrides
  })
  f.env.location.href = `${ORIGIN}/browser/?idp_id=${idp}#${fragment}`
  return captureSsoCallback(f.env)
}

beforeAll(() => {
  if (!global.TextEncoder)
    (global as unknown as { TextEncoder: unknown }).TextEncoder = TextEncoder
})

beforeEach(() => {
  window.sessionStorage.clear()
  window.localStorage.clear()
  clearSsoSession()
})

describe('Browser SSO Authorization Code with S256 PKCE', () => {
  test('authorization request binds an exact redirect, state, nonce and S256 challenge', async () => {
    const f = fake()
    const authorize = await signIn(f)
    expect(authorize.origin + authorize.pathname).toBe(
      `${ISSUER}/protocol/openid-connect/auth`
    )
    const q = authorize.searchParams
    expect(q.get('client_id')).toBe('dozer-browser')
    expect(q.get('response_type')).toBe('code')
    expect(q.get('scope')).toBe('openid profile')
    expect(q.get('redirect_uri')).toBe(REDIRECT)
    expect(q.get('response_mode')).toBe('fragment')
    expect(q.get('code_challenge_method')).toBe('S256')
    expect(q.get('prompt')).toBe('login')
    expect(q.get('state')).toMatch(/^[A-Za-z0-9_-]{43,}$/)
    expect(q.get('nonce')).toMatch(/^[A-Za-z0-9_-]{43,}$/)
    expect(q.get('state')).not.toBe(q.get('nonce'))
    expect(q.has('client_secret')).toBe(false)
    expect(pendingSsoBoltHost(f.env)).toBe(BOLT)

    f.respond(tokensFor(f))
    expect(returnTo(f, authorize)).toBe(true)
    await completeSsoLogin(() => [provider()], f.env)
    const exchange = f.requests[0]
    expect(exchange.url).toBe(`${ISSUER}/protocol/openid-connect/token`)
    expect(exchange.body.get('grant_type')).toBe('authorization_code')
    expect(exchange.body.get('code')).toBe('authorization-code-canary')
    expect(exchange.body.get('redirect_uri')).toBe(REDIRECT)
    expect(exchange.body.get('client_id')).toBe('dozer-browser')
    expect(exchange.body.has('client_secret')).toBe(false)
    const verifier = exchange.body.get('code_verifier') || ''
    expect(verifier).toMatch(/^[A-Za-z0-9_-]{43,128}$/)
    expect(base64url(createHash('sha256').update(verifier).digest())).toBe(
      q.get('code_challenge')
    )
  })

  test('a successful sign-in keeps the access token in memory only and presents it as a bearer for the provider', async () => {
    const f = fake()
    const authorize = await signIn(f)
    f.respond(tokensFor(f))
    returnTo(f, authorize)
    // The callback is scrubbed from the address bar and history before any network work.
    expect(f.urls[0]).toBe(`${ORIGIN}/browser/`)
    const result = await completeSsoLogin(() => [provider()], f.env)
    expect(result).toEqual({
      username: 'external_reader',
      providerId: 'oidc-fixture',
      boltHost: BOLT
    })
    expect(getSsoAuthToken()).toEqual({
      token: accessToken(),
      realm: 'oidc-fixture',
      boltHost: BOLT
    })
    const stored = JSON.stringify({
      ...window.sessionStorage,
      ...window.localStorage
    })
    for (const secret of [
      accessToken(),
      'refresh-canary-1',
      'authorization-code-canary',
      authorize.searchParams.get('state') || '',
      authorize.searchParams.get('nonce') || ''
    ])
      expect(stored).not.toContain(secret)
    clearSsoSession()
    expect(hasSsoSession()).toBe(false)
    expect(getSsoAuthToken()).toBeNull()
  })

  test.each([
    [
      'implicit flow',
      { auth_flow: 'implicit' },
      /Authorization Code with S256 PKCE/
    ],
    ['plain challenge', { config: { code_challenge_method: 'plain' } }, /S256/],
    [
      'a client secret',
      { token_params: { client_secret: 'secret-canary' } },
      /public client/
    ],
    [
      'a non-code response type',
      {
        params: {
          client_id: 'dozer-browser',
          response_type: 'token',
          scope: 'openid'
        }
      },
      /response_type=code/
    ],
    [
      'a plain challenge in the authorization parameters',
      { auth_params: { code_challenge_method: 'plain' } },
      /S256/
    ],
    [
      'a plain-http identity provider that is not on this machine',
      { auth_endpoint: 'http://idp.test/auth' },
      /https/
    ],
    [
      'ID-token database credentials',
      { config: { token_type_authentication: 'id_token' } },
      /access_token/
    ],
    ['a missing issuer', { issuer: undefined }, /issuer/]
  ])('refuses to start with %s', async (_, overrides, message) => {
    const f = fake()
    await expect(
      beginSsoLogin(provider(overrides as Partial<SSOProvider>), BOLT, f.env)
    ).rejects.toThrow(message)
    expect(f.navigated).toEqual([])
    expect(window.sessionStorage.length).toBe(0)
  })

  test('parameters Browser sets itself are ignored, not refused, as before', async () => {
    const f = fake()
    const configured = provider({
      params: {
        client_id: 'dozer-browser',
        response_type: 'code',
        scope: 'openid profile',
        redirect_uri: 'https://elsewhere.test/'
      } as SSOProvider['params'],
      auth_params: {
        state: 'fixed-state',
        nonce: 'fixed-nonce',
        prompt: 'login'
      },
      token_params: { code_verifier: 'fixed-verifier', audience: 'dozerdb' }
    })
    const authorize = await signIn(f, configured)
    const q = authorize.searchParams
    expect(q.get('redirect_uri')).toBe(REDIRECT)
    expect(q.get('state')).not.toBe('fixed-state')
    expect(q.get('nonce')).not.toBe('fixed-nonce')
    expect(q.get('prompt')).toBe('login')
    f.respond(tokensFor(f))
    returnTo(f, authorize)
    await completeSsoLogin(() => [configured], f.env)
    const exchange = f.requests[0].body
    expect(exchange.get('code_verifier')).not.toBe('fixed-verifier')
    expect(exchange.get('audience')).toBe('dozerdb')
  })

  test('a plain-http identity provider on this machine is accepted for development', async () => {
    const f = fake()
    const local = provider({
      auth_endpoint: 'http://localhost:8080/realms/dozer/auth',
      token_endpoint: 'http://127.0.0.1:8080/realms/dozer/token'
    })
    const authorize = await signIn(f, local)
    expect(authorize.origin).toBe('http://localhost:8080')
  })

  test('a callback to the redirect URI with or without auth_flow_step is accepted and scrubbed', async () => {
    for (const shape of [REDIRECT, `${ORIGIN}/browser/?idp_id=oidc-fixture`]) {
      const f = fake()
      const authorize = await signIn(f)
      f.respond(tokensFor(f))
      f.env.location.href = `${shape}#${new URLSearchParams({
        state: authorize.searchParams.get('state') || '',
        code: 'authorization-code-canary',
        iss: ISSUER
      })}`
      expect(captureSsoCallback(f.env)).toBe(true)
      expect(f.urls[0]).toBe(`${ORIGIN}/browser/`)
      await expect(
        completeSsoLogin(() => [provider()], f.env)
      ).resolves.toEqual(
        expect.objectContaining({ username: 'external_reader' })
      )
      clearSsoSession()
    }
  })

  test('a Browser at the server root keeps the redirect URI without a trailing slash', async () => {
    const f = fake()
    f.env.location.href = `${ORIGIN}/`
    const authorize = await signIn(f)
    expect(authorize.searchParams.get('redirect_uri')).toBe(
      `${ORIGIN}?idp_id=oidc-fixture&auth_flow_step=redirect_uri`
    )
  })

  test('a code returned in the query is scrubbed at once and completes through the same checks', async () => {
    const f = fake()
    const authorize = await signIn(f)
    f.respond(tokensFor(f))
    const response = new URLSearchParams({
      state: authorize.searchParams.get('state') || '',
      code: 'authorization-code-canary',
      iss: ISSUER,
      session_state: 'idp-session'
    })
    f.env.location.href = `${REDIRECT}&${response}`
    expect(captureSsoCallback(f.env)).toBe(true)
    expect(f.urls).toEqual([`${ORIGIN}/browser/`])
    await completeSsoLogin(() => [provider()], f.env)
    expect(f.requests[0].body.get('code')).toBe('authorization-code-canary')
    // Single use: the same query callback again finds no sign-in.
    f.env.location.href = `${REDIRECT}&${response}`
    expect(captureSsoCallback(f.env)).toBe(true)
    await expect(completeSsoLogin(() => [provider()], f.env)).rejects.toThrow(
      /no sign-in in progress/
    )
    expect(f.requests.length).toBe(1)
  })

  test('a query callback with a forged state is refused like a fragment one', async () => {
    const f = fake()
    const authorize = await signIn(f)
    f.respond(tokensFor(f))
    f.env.location.href = `${REDIRECT}&state=forged&code=authorization-code-canary`
    expect(authorize.searchParams.get('state')).not.toBe('forged')
    expect(captureSsoCallback(f.env)).toBe(true)
    await expect(completeSsoLogin(() => [provider()], f.env)).rejects.toThrow(
      /state/
    )
    expect(f.requests).toEqual([])
  })

  test('a wrong state is refused before any token request and consumes the transaction', async () => {
    const f = fake()
    const authorize = await signIn(f)
    f.respond(tokensFor(f))
    returnTo(f, authorize, { state: 'forged-state' })
    await expect(completeSsoLogin(() => [provider()], f.env)).rejects.toThrow(
      /state/
    )
    returnTo(f, authorize)
    await expect(completeSsoLogin(() => [provider()], f.env)).rejects.toThrow(
      /no sign-in in progress/
    )
    expect(f.requests).toEqual([])
    expect(hasSsoSession()).toBe(false)
  })

  test('a replayed callback is refused after a successful sign-in', async () => {
    const f = fake()
    const authorize = await signIn(f)
    f.respond(tokensFor(f))
    returnTo(f, authorize)
    await completeSsoLogin(() => [provider()], f.env)
    clearSsoSession()
    returnTo(f, authorize)
    await expect(completeSsoLogin(() => [provider()], f.env)).rejects.toThrow(
      /no sign-in in progress/
    )
    expect(f.requests.length).toBe(1)
    expect(hasSsoSession()).toBe(false)
  })

  test.each([
    [
      'another provider id',
      (f: Fake, a: URL) => returnTo(f, a, {}, 'oidc-other'),
      [provider(), provider({ id: 'oidc-other' })]
    ],
    [
      'another issuer in the response',
      (f: Fake, a: URL) =>
        returnTo(f, a, { iss: 'https://evil.test/realms/dozer' }),
      [provider()]
    ],
    [
      'a rediscovered provider with another token endpoint',
      (f: Fake, a: URL) => returnTo(f, a),
      [provider({ token_endpoint: 'https://evil.test/token' })]
    ],
    [
      'a rediscovered provider with another client',
      (f: Fake, a: URL) => returnTo(f, a),
      [
        provider({
          params: {
            client_id: 'other',
            response_type: 'code',
            scope: 'openid profile'
          } as SSOProvider['params']
        })
      ]
    ]
  ])(
    'provider mix-up through %s is refused',
    async (_, callback, providers) => {
      const f = fake()
      const authorize = await signIn(f)
      f.respond(tokensFor(f))
      callback(f, authorize)
      await expect(completeSsoLogin(() => providers, f.env)).rejects.toThrow(
        /provider/
      )
      expect(f.requests).toEqual([])
      expect(hasSsoSession()).toBe(false)
    }
  )

  test('a flow older than ten minutes is refused', async () => {
    const f = fake()
    const authorize = await signIn(f)
    f.respond(tokensFor(f))
    f.clock.now += 10 * 60 * 1000 + 1
    returnTo(f, authorize)
    await expect(completeSsoLogin(() => [provider()], f.env)).rejects.toThrow(
      /expired/
    )
    expect(f.requests).toEqual([])
  })

  test('an expired pending sign-in is removed from session storage', async () => {
    const f = fake()
    await signIn(f)
    expect(window.sessionStorage.getItem(SSO_TRANSACTION_KEY)).not.toBeNull()
    f.clock.now += 10 * 60 * 1000 + 1
    expect(pendingSsoBoltHost(f.env)).toBeNull()
    expect(window.sessionStorage.getItem(SSO_TRANSACTION_KEY)).toBeNull()
  })

  test('every page start removes an expired pending sign-in, and keeps a fresh one', async () => {
    const f = fake()
    await signIn(f)
    f.env.location.href = `${ORIGIN}/browser/`
    expect(captureSsoCallback(f.env)).toBe(false)
    expect(window.sessionStorage.getItem(SSO_TRANSACTION_KEY)).not.toBeNull()
    f.clock.now += 10 * 60 * 1000 + 1
    expect(captureSsoCallback(f.env)).toBe(false)
    expect(window.sessionStorage.getItem(SSO_TRANSACTION_KEY)).toBeNull()
  })

  test('an abandoned callback leaves no pending sign-in or code behind', async () => {
    const f = fake()
    const authorize = await signIn(f)
    returnTo(f, authorize)
    abandonSsoCallback(f.env)
    expect(hasSsoCallback()).toBe(false)
    expect(window.sessionStorage.getItem(SSO_TRANSACTION_KEY)).toBeNull()
    await expect(completeSsoLogin(() => [provider()], f.env)).rejects.toThrow(
      /no single sign-on callback/
    )
    expect(f.requests).toEqual([])
  })

  test.each([
    ['a different nonce', { nonce: 'other-nonce' }, /nonce/],
    ['another audience', { aud: 'other-client' }, /audience/],
    ['another issuer', { iss: 'https://evil.test/realms/dozer' }, /issuer/],
    ['an expired ID token', { exp: 1 }, /expired/],
    ['a second audience without azp', { aud: ['dozer-browser', 'x'] }, /azp/]
  ])(
    'an ID token with %s establishes no session',
    async (_, claims, message) => {
      const f = fake()
      const authorize = await signIn(f)
      f.respond(tokensFor(f, claims))
      returnTo(f, authorize)
      await expect(completeSsoLogin(() => [provider()], f.env)).rejects.toThrow(
        message
      )
      expect(hasSsoSession()).toBe(false)
    }
  )

  test('an authorization error is reported by its code only', async () => {
    const f = fake()
    const authorize = await signIn(f)
    returnTo(f, authorize, {
      error: 'access_denied',
      error_description: '<img src=x> description-canary'
    })
    const failure = completeSsoLogin(() => [provider()], f.env)
    await expect(failure).rejects.toThrow(/access_denied/)
    await expect(failure).rejects.not.toThrow(/description-canary/)
    expect(f.requests).toEqual([])
  })

  test('a token response that is not a bearer access token is refused', async () => {
    const f = fake()
    const authorize = await signIn(f)
    f.respond(body => ({
      ...(tokensFor(f)(body) as object),
      token_type: 'DPoP'
    }))
    returnTo(f, authorize)
    await expect(completeSsoLogin(() => [provider()], f.env)).rejects.toThrow(
      /bearer/i
    )
    expect(hasSsoSession()).toBe(false)
  })

  test('endpoints come from the issuer discovery document when not configured', async () => {
    const f = fake()
    const configured = provider({
      auth_endpoint: undefined,
      token_endpoint: undefined,
      well_known_discovery_uri: `${ISSUER}/.well-known/openid-configuration`
    } as Partial<SSOProvider>)
    f.respond(() => ({
      issuer: ISSUER,
      authorization_endpoint: `${ISSUER}/discovered-auth`,
      token_endpoint: `${ISSUER}/discovered-token`
    }))
    const authorize = await signIn(f, configured)
    expect(authorize.pathname).toBe('/realms/dozer/discovered-auth')
    f.respond(tokensFor(f))
    returnTo(f, authorize)
    await completeSsoLogin(() => [configured], f.env)
    expect(f.requests[1].url).toBe(`${ISSUER}/discovered-token`)
  })

  test('a discovery document for another issuer is refused', async () => {
    const f = fake()
    f.respond(() => ({
      issuer: 'https://evil.test/realms/dozer',
      authorization_endpoint: 'https://evil.test/auth',
      token_endpoint: 'https://evil.test/token'
    }))
    await expect(
      signIn(
        f,
        provider({
          auth_endpoint: undefined,
          token_endpoint: undefined,
          well_known_discovery_uri: `${ISSUER}/.well-known/openid-configuration`
        } as Partial<SSOProvider>)
      )
    ).rejects.toThrow(/issuer/)
    expect(f.navigated).toEqual([])
  })
})

describe('Browser SSO session renewal', () => {
  async function signedIn(refreshToken = true) {
    const f = fake()
    const authorize = await signIn(f)
    const tokens = tokensFor(f)
    f.respond(body => {
      const reply: Record<string, unknown> = tokens(body)
      if (!refreshToken) delete reply.refresh_token
      return reply
    })
    returnTo(f, authorize)
    await completeSsoLogin(() => [provider()], f.env)
    return f
  }

  test('renewal is single-flight and keeps the same subject', async () => {
    const f = await signedIn()
    f.respond(() => ({
      token_type: 'Bearer',
      access_token: accessToken('subject-reader', { renewed: true }),
      refresh_token: 'refresh-canary-2'
    }))
    const [a, b] = await Promise.all([
      refreshSsoSession(f.env),
      refreshSsoSession(f.env)
    ])
    expect(a).toEqual(b)
    const refreshes = f.requests.filter(
      r => r.body.get('grant_type') === 'refresh_token'
    )
    expect(refreshes.length).toBe(1)
    expect(refreshes[0].body.get('refresh_token')).toBe('refresh-canary-1')
    expect(refreshes[0].body.get('client_id')).toBe('dozer-browser')
    expect(getSsoAuthToken()?.token).toBe(
      accessToken('subject-reader', { renewed: true })
    )
  })

  test('a renewal for another subject ends the session', async () => {
    const f = await signedIn()
    f.respond(() => ({
      token_type: 'Bearer',
      access_token: accessToken('subject-admin')
    }))
    await expect(refreshSsoSession(f.env)).rejects.toThrow(/identity/)
    expect(hasSsoSession()).toBe(false)
  })

  test('a late renewal cannot resurrect a disconnected session', async () => {
    const f = await signedIn()
    let release: () => void = () => {}
    const gate = new Promise<void>(resolve => (release = resolve))
    const original = f.env.fetch
    f.env.fetch = (async (url: string, init: RequestInit) => {
      await gate
      return original(url, init)
    }) as unknown as typeof fetch
    f.respond(() => ({
      token_type: 'Bearer',
      access_token: accessToken('subject-reader', { late: true })
    }))
    const late = refreshSsoSession(f.env)
    clearSsoSession()
    release()
    await expect(late).rejects.toThrow(/ended/)
    expect(hasSsoSession()).toBe(false)
    expect(getSsoAuthToken()).toBeNull()
  })

  test('an identity provider that cannot be reached during renewal ends the session', async () => {
    const f = await signedIn()
    f.env.fetch = (async () => {
      throw new TypeError('network down')
    }) as unknown as typeof fetch
    await expect(refreshSsoSession(f.env)).rejects.toThrow(
      /could not be reached/
    )
    expect(hasSsoSession()).toBe(false)
    expect(getSsoAuthToken()).toBeNull()
  })

  test('a renewal for the same subject from another issuer ends the session', async () => {
    const f = await signedIn()
    f.respond(() => ({
      token_type: 'Bearer',
      access_token: jwt({ iss: 'https://evil.test', sub: 'subject-reader' })
    }))
    await expect(refreshSsoSession(f.env)).rejects.toThrow(/identity/)
    expect(hasSsoSession()).toBe(false)
  })

  test('a renewal answered after another sign-in replaced the session cannot change the new session', async () => {
    const f = await signedIn()
    let release: () => void = () => {}
    const gate = new Promise<void>(resolve => (release = resolve))
    const original = f.env.fetch
    f.env.fetch = (async (url: string, init: RequestInit) => {
      await gate
      return original(url, init)
    }) as unknown as typeof fetch
    f.respond(() => ({
      token_type: 'Bearer',
      access_token: accessToken('subject-reader', { late: true })
    }))
    const late = refreshSsoSession(f.env)
    // Another sign-in (here as another subject) completes while the first session's renewal is in flight.
    f.env.fetch = original
    const authorize = await signIn(f)
    f.respond(tokensFor(f, { sub: 'subject-admin' }))
    returnTo(f, authorize)
    await completeSsoLogin(() => [provider()], f.env)
    const second = getSsoAuthToken()
    release()
    await expect(late).rejects.toThrow(/ended/)
    expect(getSsoAuthToken()).toEqual(second)
  })

  // connectionLostEpic relies on this: a failed renewal of the current session has always ended that session,
  // and only a renewal overtaken by a disconnect or another sign-in fails as SsoSessionEnded.
  test.each([
    [
      'the identity provider refuses it',
      (f: Fake) => f.respond(() => ({ error: 'invalid_grant' }), 400)
    ],
    [
      'the identity provider cannot be reached',
      (f: Fake) => {
        f.env.fetch = (async () => {
          throw new TypeError('network down')
        }) as unknown as typeof fetch
      }
    ],
    [
      'the reply is not a bearer token',
      (f: Fake) => f.respond(() => ({ token_type: 'mac', access_token: 'x' }))
    ],
    [
      'the token is malformed',
      (f: Fake) =>
        f.respond(() => ({ token_type: 'Bearer', access_token: 'not-a-jwt' }))
    ],
    [
      'the token names another subject',
      (f: Fake) =>
        f.respond(() => ({
          token_type: 'Bearer',
          access_token: accessToken('subject-admin')
        }))
    ],
    // The sign-in issued no refresh token, so the renewal cannot even be asked for.
    ['the session has no refresh token', null]
  ])('every failed renewal ends its own session: %s', async (_case, fail) => {
    const f = await signedIn(fail !== null)
    if (fail) fail(f)
    else expect(hasSsoSession()).toBe(true)
    const renewal = refreshSsoSession(f.env)
    await expect(renewal).rejects.toBeInstanceOf(SsoError)
    await expect(renewal).rejects.not.toBeInstanceOf(SsoSessionEnded)
    expect(hasSsoSession()).toBe(false)
  })

  test('a renewal overtaken by a disconnect fails as SsoSessionEnded and leaves a later session alone', async () => {
    const f = await signedIn()
    let release: () => void = () => {}
    const gate = new Promise<void>(resolve => (release = resolve))
    const original = f.env.fetch
    f.env.fetch = (async (url: string, init: RequestInit) => {
      await gate
      return original(url, init)
    }) as unknown as typeof fetch
    f.respond(() => ({ error: 'invalid_grant' }), 400)
    const overtaken = refreshSsoSession(f.env)
    clearSsoSession()
    f.env.fetch = original
    const authorize = await signIn(f)
    f.respond(tokensFor(f))
    returnTo(f, authorize)
    await completeSsoLogin(() => [provider()], f.env)
    release()
    await expect(overtaken).rejects.toBeInstanceOf(SsoSessionEnded)
    expect(hasSsoSession()).toBe(true)
  })

  test('a failed renewal clears the session', async () => {
    const f = await signedIn()
    f.respond(() => ({ error: 'invalid_grant' }), 400)
    await expect(refreshSsoSession(f.env)).rejects.toThrow(/invalid_grant/)
    expect(hasSsoSession()).toBe(false)
  })
})
