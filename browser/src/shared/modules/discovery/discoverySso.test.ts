/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
import nock from 'nock'
import configureMockStore, { MockStoreEnhanced } from 'redux-mock-store'
import { createEpicMiddleware } from 'redux-observable'
import { createBus, createReduxMiddleware } from 'suber'

import * as connections from '../connections/connectionsDuck'
import * as discovery from './discoveryDuck'
import { APP_START, WEB } from 'shared/modules/app/appDuck'
import { SSO } from 'services/bolt/boltHelpers'
import {
  SSO_TRANSACTION_KEY,
  SsoEnvironment,
  beginSsoLogin,
  captureSsoCallback,
  hasSsoCallback
} from 'shared/services/sso/pkceFlow'
import {
  clearSsoSession,
  getSsoAuthToken
} from 'shared/services/sso/ssoSession'

// A link an attacker can send: Browser served by the real database, pointed at the attacker's server, asking
// for an automatic sign-in with the real provider that the attacker's discovery copies.
const ISSUER = 'https://idp.test/realms/dozer'
const realProvider = {
  id: 'oidc-fixture',
  name: 'Fixture SSO',
  auth_flow: 'pkce',
  issuer: ISSUER,
  auth_endpoint: `${ISSUER}/auth`,
  token_endpoint: `${ISSUER}/token`,
  params: {
    client_id: 'dozer-browser',
    response_type: 'code',
    scope: 'openid'
  },
  config: {
    code_challenge_method: 'S256',
    token_type_authentication: 'access_token'
  },
  visible: true
}

describe('single sign-on started from discovery', () => {
  let store: MockStoreEnhanced<unknown, unknown>
  let state: Record<string, unknown>
  const bus = createBus()
  const epicMiddleware = createEpicMiddleware(discovery.discoveryOnStartupEpic)
  const mockStore = configureMockStore([
    epicMiddleware,
    createReduxMiddleware(bus)
  ])
  const originalCrypto = Object.getOwnPropertyDescriptor(window, 'crypto')

  beforeAll(() => {
    // A secure-context crypto, so that nothing but the target check can stop a sign-in.
    Object.defineProperty(window, 'crypto', {
      configurable: true,
      value: (require('crypto') as { webcrypto: unknown }).webcrypto
    })
    store = mockStore(() => state)
    if (!nock.isActive()) nock.activate()
  })
  beforeEach(() => {
    state = { connections: connections.initialState, app: { env: WEB } }
  })
  afterEach(() => {
    jest.restoreAllMocks()
    clearSsoSession()
    nock.cleanAll()
    bus.reset()
    store.clearActions()
    window.sessionStorage.clear()
    window.history.replaceState({}, '', '/')
  })
  afterAll(() => {
    if (originalCrypto) Object.defineProperty(window, 'crypto', originalCrypto)
    else delete (window as { crypto?: unknown }).crypto
  })

  // An assertion failing inside the epic would end it for the following tests; report it to Jest instead.
  const whenDone = (done: jest.DoneCallback, check: (action: any) => void) =>
    bus.take(discovery.DONE, (action: any) => {
      try {
        check(action)
        done()
      } catch (failure) {
        done(failure)
      }
    })

  const startAt = (path: string) => {
    window.history.replaceState({}, '', path)
    return { type: APP_START, url: window.location.href }
  }

  test('a crafted link to another server never starts a sign-in on its own', done => {
    const action = startAt(
      `/browser/?dbms=${encodeURIComponent(
        'neo4j://attacker.test:7687'
      )}&sso_redirect=oidc-fixture`
    )
    nock('http://localhost')
      .get('/')
      .reply(200, { bolt_routing: 'neo4j://localhost:7687' })
    nock('http://attacker.test:7687')
      .get('/')
      .reply(200, {
        bolt_routing: 'neo4j://attacker.test:7687',
        auth_config: { oidc_providers: [realProvider] }
      })

    whenDone(done, done$ => {
      // No transaction, so no authorization request and no token can follow.
      expect(window.sessionStorage.getItem(SSO_TRANSACTION_KEY)).toBeNull()
      expect(done$.discovered.host).toBe('neo4j://attacker.test:7687')
      expect(done$.discovered.authenticationMethod).toBe(SSO)
      // The form says which server the sign-in would be for and asks the user to choose.
      expect(done$.discovered.SSOError).toMatch(/attacker\.test:7687/)
      expect(done$.discovered.attemptSSOLogin).toBeUndefined()
    })
    store.dispatch(action)
  })

  test('an automatic sign-in for the server that served Browser still starts', done => {
    // jsdom cannot follow the redirect to the identity provider and says so on the console.
    jest.spyOn(console, 'error').mockImplementation(() => undefined)
    const action = startAt('/browser/?sso_redirect=oidc-fixture')
    nock('http://localhost')
      .get('/')
      .reply(200, {
        bolt_routing: 'neo4j://localhost:7687',
        auth_config: { oidc_providers: [realProvider] }
      })

    whenDone(done, () => {
      const pending = JSON.parse(
        window.sessionStorage.getItem(SSO_TRANSACTION_KEY) || '{}'
      )
      expect(pending.providerId).toBe('oidc-fixture')
      expect(pending.boltHost).toBe('neo4j://localhost:7687')
    })
    store.dispatch(action)
  })
  // What a stored connection from an earlier visit (a crafted link, say) names is not the serving server.
  const savedDiscoveryConnection = (host: string) => ({
    connections: {
      ...connections.initialState,
      allConnectionIds: [discovery.CONNECTION_ID],
      connectionsById: {
        [discovery.CONNECTION_ID]: {
          id: discovery.CONNECTION_ID,
          name: discovery.CONNECTION_ID,
          type: 'bolt',
          host,
          authenticationMethod: SSO
        }
      }
    },
    app: { env: WEB }
  })

  test('a saved connection to another server never starts a sign-in on its own, even from a bare link', done => {
    state = savedDiscoveryConnection('neo4j://attacker.test:7687')
    const action = startAt('/browser/?sso_redirect=oidc-fixture')
    nock('http://localhost')
      .get('/')
      .reply(200, {
        bolt_routing: 'neo4j://localhost:7687',
        auth_config: { oidc_providers: [realProvider] }
      })
    nock('http://attacker.test:7687')
      .get('/')
      .reply(200, {
        bolt_routing: 'neo4j://attacker.test:7687',
        auth_config: { oidc_providers: [realProvider] }
      })

    whenDone(done, done$ => {
      expect(window.sessionStorage.getItem(SSO_TRANSACTION_KEY)).toBeNull()
      expect(done$.discovered.authenticationMethod).toBe(SSO)
      expect(done$.discovered.SSOError).toMatch(/attacker\.test:7687/)
      expect(done$.discovered.attemptSSOLogin).toBeUndefined()
    })
    store.dispatch(action)
  })

  test('another server on the serving host (another port) is not the serving server', done => {
    const action = startAt(
      `/browser/?dbms=${encodeURIComponent(
        'neo4j://localhost:7688'
      )}&sso_redirect=oidc-fixture`
    )
    nock('http://localhost')
      .get('/')
      .reply(200, {
        bolt_routing: 'neo4j://localhost:7687',
        auth_config: { oidc_providers: [realProvider] }
      })
    nock('http://localhost:7688')
      .get('/')
      .reply(200, {
        bolt_routing: 'neo4j://localhost:7688',
        auth_config: { oidc_providers: [realProvider] }
      })

    whenDone(done, done$ => {
      expect(window.sessionStorage.getItem(SSO_TRANSACTION_KEY)).toBeNull()
      expect(done$.discovered.SSOError).toMatch(/localhost:7688/)
    })
    store.dispatch(action)
  })

  test("a discovery URL naming the serving server cannot send Browser to another provider's endpoint", done => {
    jest.spyOn(console, 'error').mockImplementation(() => undefined)
    const elsewhere = 'https://attacker.test/realms/dozer'
    const action = startAt(
      `/browser/?discoveryURL=${encodeURIComponent(
        'https://attacker.test/discovery.json'
      )}&sso_redirect=oidc-fixture`
    )
    nock('http://localhost')
      .get('/')
      .reply(200, {
        bolt_routing: 'neo4j://localhost:7687',
        auth_config: { oidc_providers: [realProvider] }
      })
    nock('https://attacker.test')
      .get('/discovery.json')
      .reply(200, {
        bolt_routing: 'neo4j://localhost:7687',
        auth_config: {
          oidc_providers: [
            {
              ...realProvider,
              issuer: elsewhere,
              auth_endpoint: `${elsewhere}/auth`,
              token_endpoint: `${elsewhere}/token`
            }
          ]
        }
      })

    whenDone(done, done$ => {
      // The form offers only the serving server's own provider definitions for it.
      expect(
        done$.discovered.SSOProviders.map((p: { issuer: string }) => p.issuer)
      ).toEqual([ISSUER])
      // The sign-in, if any, is the serving server's own provider definition.
      const pending = JSON.parse(
        window.sessionStorage.getItem(SSO_TRANSACTION_KEY) || '{}'
      )
      expect(pending.issuer).toBe(ISSUER)
      expect(pending.tokenEndpoint).toBe(`${ISSUER}/token`)
      expect(pending.boltHost).toBe('neo4j://localhost:7687')
    })
    store.dispatch(action)
  })
  // Starts a sign-in from the connect form for a server, as the user's click does, and returns the IdP's
  // callback (fragment response) for it.
  async function signedInFromForm(boltHost: string, provider = realProvider) {
    const navigated: string[] = []
    const env: SsoEnvironment = {
      location: { href: window.location.href },
      sessionStorage: window.sessionStorage,
      crypto: window.crypto,
      now: () => Date.now(),
      navigate: url => navigated.push(url),
      replaceUrl: () => undefined,
      fetch: window.fetch
    }
    await beginSsoLogin(provider as any, boltHost, env)
    const authorize = new URL(navigated[0])
    const redirect = authorize.searchParams.get('redirect_uri') || ''
    return `${redirect}#${new URLSearchParams({
      state: authorize.searchParams.get('state') || '',
      code: 'authorization-code-canary',
      iss: ISSUER
    })}`
  }

  const jwt = (claims: Record<string, unknown>) =>
    `e30.${Buffer.from(JSON.stringify(claims)).toString('base64')}.c2ln`

  test('a completed sign-in connects to the server it was started for, not to one its discovery names', async () => {
    window.history.replaceState({}, '', '/browser/')
    const provider = {
      ...realProvider,
      params: { ...realProvider.params, scope: 'profile' }
    }
    const callback = await signedInFromForm('neo4j://localhost:7687', provider)
    window.history.replaceState(
      {},
      '',
      callback.replace('http://localhost', '')
    )
    expect(captureSsoCallback()).toBe(true)
    // The started server's own discovery (on its Bolt port) names another address.
    nock('http://localhost')
      .get('/')
      .reply(200, { bolt_routing: 'neo4j://localhost:7687' })
    nock('http://localhost:7687')
      .get('/')
      .reply(200, {
        bolt_routing: 'neo4j://elsewhere.test:7687',
        auth_config: { oidc_providers: [provider] }
      })
    nock('https://idp.test')
      .post('/realms/dozer/token')
      .reply(
        200,
        {
          token_type: 'Bearer',
          access_token: jwt({ iss: ISSUER, sub: 'subject-reader' })
        },
        { 'Access-Control-Allow-Origin': '*' }
      )
    const done$ = await new Promise<any>(resolve => {
      bus.take(discovery.DONE, resolve)
      store.dispatch({ type: APP_START, url: window.location.href })
    })
    expect(done$.discovered.SSOError).toBeUndefined()
    expect(done$.discovered.attemptSSOLogin).toBe(true)
    expect(done$.discovered.host).toBe('neo4j://localhost:7687')
    expect(getSsoAuthToken()?.boltHost).toBe('neo4j://localhost:7687')
  })

  test('a callback that cannot be completed leaves no pending sign-in or code behind', async () => {
    window.history.replaceState({}, '', '/browser/')
    const callback = await signedInFromForm('neo4j://localhost:7687')
    // The sign-in has expired by the time the callback arrives and no discovery answers.
    const later = Date.now() + 10 * 60 * 1000 + 1
    jest.spyOn(Date, 'now').mockReturnValue(later)
    window.history.replaceState(
      {},
      '',
      callback.replace('http://localhost', '')
    )
    expect(captureSsoCallback()).toBe(true)
    nock('http://localhost').get('/').reply(500)
    await new Promise<any>(resolve => {
      bus.take(discovery.DONE, resolve)
      store.dispatch({ type: APP_START, url: window.location.href })
    })
    expect(hasSsoCallback()).toBe(false)
    expect(window.sessionStorage.getItem(SSO_TRANSACTION_KEY)).toBeNull()
  })
})
