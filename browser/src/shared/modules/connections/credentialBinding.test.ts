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
import { applyMiddleware, combineReducers, createStore } from 'redux'
import { combineEpics, createEpicMiddleware } from 'redux-observable'

import connectionsReducer, * as connections from './connectionsDuck'
import discoveryReducer, * as discovery from '../discovery/discoveryDuck'
import { APP_START, WEB } from 'shared/modules/app/appDuck'
import {
  initialClientSettings,
  initialState as metaInitialState
} from 'shared/modules/dbMeta/dbMetaDuck'
import bolt from 'services/bolt/bolt'
import { NATIVE, SSO } from 'services/bolt/boltHelpers'
import * as ls from 'shared/services/localstorage'

jest.mock('lodash-es/debounce', () => (fn: any) => fn)
jest.mock('services/bolt/bolt', () => ({
  closeConnection: jest.fn(),
  openConnection: jest.fn(),
  directConnect: jest.fn()
}))

// The user once connected to the server that serves Browser and let Browser remember the password. A link
// (anyone can send one) then names another server, or another user on the same server.
const REAL = 'neo4j://localhost:7687'
const SECRET = 'saved-password-canary'
const ID = discovery.CONNECTION_ID

const savedConnection = {
  id: ID,
  host: REAL,
  username: 'neo4j',
  password: SECRET,
  db: null,
  authEnabled: true,
  authenticationMethod: NATIVE
}

const openConnection = bolt.openConnection as jest.Mock

// Browser learns whether it may keep passwords from the server it connected to; at page start it does not know
// yet and stores none. `retentionKnown` starts as if a community server had already said yes.
function startBrowser(
  path: string,
  { retentionKnown = false, saved = savedConnection } = {}
) {
  const stored: Record<string, string> = {}
  ls.setStorage({
    setItem: (key: string, value: string) => (stored[key] = value)
  } as Partial<Storage> as Storage)
  ls.applyKeys('connections')

  let endStartup: (type: string) => void = () => undefined
  const ended = new Promise<string>(resolve => (endStartup = resolve))
  const endOfStartup = () => (next: any) => (action: any) => {
    const result = next(action)
    if (
      action.type === connections.STARTUP_CONNECTION_SUCCESS ||
      action.type === connections.STARTUP_CONNECTION_FAILED
    )
      endStartup(action.type)
    return result
  }
  const store = createStore(
    combineReducers({
      connections: connectionsReducer,
      discovery: discoveryReducer,
      app: (s: any = { env: WEB }) => s,
      settings: (s: any = { connectionTimeout: 30 }) => s,
      meta: (
        s: any = retentionKnown
          ? {
              server: { edition: 'community' },
              settings: initialClientSettings
            }
          : metaInitialState
      ) => s
    }),
    {
      connections: {
        ...connections.initialState,
        allConnectionIds: [ID],
        connectionsById: {
          [ID]: { ...saved } as connections.Connection
        }
      }
    } as any,
    applyMiddleware(
      createEpicMiddleware(
        combineEpics(
          discovery.discoveryOnStartupEpic,
          connections.startupConnectEpic,
          connections.retainCredentialsSettingsEpic
        )
      ),
      ls.createReduxMiddleware(),
      endOfStartup
    )
  )
  window.history.replaceState({}, '', path)
  store.dispatch({ type: APP_START, url: window.location.href })
  return {
    store,
    ended,
    remembered: () =>
      JSON.parse(stored['neo4j.connections']).connectionsById[ID] ?? null
  }
}

const offersBolt = (origin: string, bolt: string) =>
  nock(origin).get('/').reply(200, { bolt_routing: bolt }).persist()

const sentTheSavedPassword = () =>
  openConnection.mock.calls
    .map(([connection]) => connection)
    .filter(connection => connection.password === SECRET)

describe('a remembered password is sent only to the server and user it was entered for', () => {
  beforeAll(() => {
    if (!nock.isActive()) nock.activate()
  })
  beforeEach(() => {
    openConnection.mockReset()
    offersBolt('http://localhost', REAL)
    offersBolt('http://evil.test:7687', 'bolt://evil.test:7687')
    offersBolt('http://evil.test:7474', 'bolt://evil.test:7687')
  })
  afterEach(() => {
    nock.cleanAll()
    window.sessionStorage.clear()
    window.history.replaceState({}, '', '/')
  })

  test('without a link, Browser still connects to the remembered server on its own', async () => {
    openConnection.mockResolvedValue(undefined)
    const browser = startBrowser('/browser/')
    expect(await browser.ended).toBe(connections.STARTUP_CONNECTION_SUCCESS)
    expect(sentTheSavedPassword().map(c => c.host)).toEqual([REAL])
  })

  test('a dbms link to another server opens the form for it with no password', async () => {
    // The other server accepts anything, as an attacker's would.
    openConnection.mockResolvedValue(undefined)
    const browser = startBrowser(
      `/browser/?dbms=${encodeURIComponent('bolt://evil.test:7687')}`
    )
    expect(await browser.ended).toBe(connections.STARTUP_CONNECTION_FAILED)
    expect(sentTheSavedPassword()).toEqual([])
    const shown = connections.getConnectionData(browser.store.getState(), ID)
    expect(shown?.host).toBe('bolt://evil.test:7687')
    expect(shown?.password).toBe('')
    expect(shown?.username).not.toBe('neo4j')
    // The remembered server and user are kept for the next visit (the password too, below, once Browser knows it
    // may keep passwords).
    expect(browser.remembered()).toMatchObject({
      host: REAL,
      username: 'neo4j',
      password: ''
    })
  })

  test('a link to another server keeps the remembered password when Browser may keep passwords', async () => {
    openConnection.mockResolvedValue(undefined)
    const browser = startBrowser(
      `/browser/?dbms=${encodeURIComponent('bolt://evil.test:7687')}`,
      { retentionKnown: true }
    )
    await browser.ended
    expect(sentTheSavedPassword()).toEqual([])
    expect(browser.remembered()).toMatchObject({
      host: REAL,
      username: 'neo4j',
      password: SECRET
    })
  })

  test('a discovery URL naming another server gets no password when the remembered server fails', async () => {
    openConnection.mockImplementation((connection: any) =>
      connection.host === REAL
        ? Promise.reject(new Error('remembered server is down'))
        : Promise.resolve()
    )
    const browser = startBrowser(
      `/browser/?discoveryURL=${encodeURIComponent('http://evil.test:7474/')}`
    )
    expect(await browser.ended).toBe(connections.STARTUP_CONNECTION_FAILED)
    expect(sentTheSavedPassword().map(c => c.host)).toEqual([REAL])
    expect(browser.remembered()).toMatchObject({
      host: REAL,
      username: 'neo4j',
      password: ''
    })
  })

  test('a link naming another user and database keeps the remembered server, user and database', async () => {
    openConnection.mockResolvedValue(undefined)
    const browser = startBrowser(
      `/browser/?dbms=${encodeURIComponent('neo4j://admin@evil.test:7687')}&db=other`
    )
    await browser.ended
    expect(sentTheSavedPassword()).toEqual([])
    expect(browser.remembered()).toMatchObject({
      host: REAL,
      username: 'neo4j',
      password: ''
    })
    expect(browser.remembered().requestedUseDb).toBeUndefined()
  })

  test('a link naming another user on the remembered server does not try the password as that user', async () => {
    openConnection.mockRejectedValue(new Error('wrong password'))
    const browser = startBrowser(
      `/browser/?dbms=${encodeURIComponent('neo4j://admin@localhost:7687')}`
    )
    await browser.ended
    expect(sentTheSavedPassword()).toEqual([])
    expect(browser.remembered()).toMatchObject({
      host: REAL,
      username: 'neo4j',
      password: ''
    })
  })

  test('only the user connecting on the form makes a linked server the remembered one', async () => {
    openConnection.mockResolvedValue(undefined)
    const browser = startBrowser(
      `/browser/?dbms=${encodeURIComponent('bolt://evil.test:7687')}`,
      { retentionKnown: true }
    )
    await browser.ended
    // A connection made without the user (as a startup connection would be) confirms nothing.
    browser.store.dispatch(connections.setActiveConnection(ID))
    expect(browser.remembered()).toMatchObject({ host: REAL })
    browser.store.dispatch(
      connections.connectedByUser({
        id: ID,
        host: 'bolt://evil.test:7687',
        username: 'other_user',
        password: 'typed-password'
      })
    )
    expect(browser.remembered()).toMatchObject({
      host: 'bolt://evil.test:7687',
      username: 'other_user',
      password: 'typed-password'
    })
  })

  test('an explicit disconnect forgets the remembered password while a link is pending', async () => {
    openConnection.mockResolvedValue(undefined)
    const browser = startBrowser(
      `/browser/?dbms=${encodeURIComponent('bolt://evil.test:7687')}`,
      { retentionKnown: true }
    )
    await browser.ended
    expect(browser.remembered()).toMatchObject({ password: SECRET })
    browser.store.dispatch(connections.disconnectAction(ID))
    expect(browser.remembered()).toMatchObject({ host: REAL, password: '' })
  })

  test('a password held in memory only (retention off) is not used for another server either', async () => {
    openConnection.mockResolvedValue(undefined)
    const browser = startBrowser('/browser/')
    await browser.ended
    browser.store.dispatch(connections.setRetainCredentials(false))
    browser.store.dispatch(
      discovery.updateDiscoveryConnection({ host: 'bolt://evil.test:7687' })
    )
    const data = connections.getConnectionData(browser.store.getState(), ID)
    expect(data?.host).toBe('bolt://evil.test:7687')
    expect(data?.password).toBe('')
  })

  test("a discovery URL naming another server never gives that server's providers to the remembered one", async () => {
    // The serving server and the link's server each list a provider; the remembered (serving) server's own
    // provider is stored with it from an earlier visit.
    const provider = (id: string, issuer: string) => ({
      id,
      name: id,
      auth_flow: 'pkce',
      issuer,
      auth_endpoint: `${issuer}/auth`,
      token_endpoint: `${issuer}/token`,
      params: { client_id: 'browser', response_type: 'code', scope: 'openid' },
      config: { code_challenge_method: 'S256' },
      visible: true
    })
    const own = provider('own-idp', 'https://idp.test/realms/own')
    const linked = provider('link-idp', 'https://idp.evil.test/realms/evil')
    nock.cleanAll()
    nock('http://localhost')
      .get('/')
      .reply(200, {
        bolt_routing: REAL,
        auth_config: { oidc_providers: [own] }
      })
      .persist()
    nock('http://sso.evil.test:7474')
      .get('/')
      .reply(200, {
        bolt_routing: 'bolt://sso.evil.test:7687',
        auth_config: { oidc_providers: [linked] }
      })
      .persist()
    // The remembered server is reachable, so Browser connects to it with the remembered login.
    openConnection.mockResolvedValue(undefined)
    const browser = startBrowser(
      `/browser/?discoveryURL=${encodeURIComponent(
        'http://sso.evil.test:7474/'
      )}`,
      {
        saved: {
          ...savedConnection,
          SSOProviders: [own],
          SSOProvidersFor: REAL
        } as any
      }
    )
    expect(await browser.ended).toBe(connections.STARTUP_CONNECTION_SUCCESS)
    expect(sentTheSavedPassword().map(c => c.host)).toEqual([REAL])
    // Later the connection ends; the connect form for the remembered server offers only that server's providers.
    browser.store.dispatch(connections.disconnectAction(ID))
    const shown = connections.getConnectionData(browser.store.getState(), ID)
    expect(shown?.host).toBe(REAL)
    expect((shown?.SSOProviders ?? []).map(({ id }) => id)).toEqual(['own-idp'])
  })
})

// The single sign-on providers Browser offers or stores for a server come only from that server's own discovery.
// A discovery URL is anyone's JSON: it may claim to describe a server it does not run on, even reusing that
// server's provider id, so its providers are dropped unless it is served by the server it names.
describe("a link's discovery never supplies another server's single sign-on providers", () => {
  const B = 'neo4j://b.test:7687'
  const provider = (id: string, issuer: string) => ({
    id,
    name: 'Company SSO',
    auth_flow: 'pkce',
    issuer,
    auth_endpoint: `${issuer}/auth`,
    token_endpoint: `${issuer}/token`,
    params: { client_id: 'browser', response_type: 'code', scope: 'openid' },
    config: { code_challenge_method: 'S256' },
    visible: true
  })
  const OWN_ISSUER = 'https://idp.b.test/realms/b'
  const EVIL_ISSUER = 'https://idp.evil.test/realms/evil'
  const bOwn = provider('oidc-b', OWN_ISSUER)
  // The attacker's discovery claims to be B's and reuses B's provider id, plus one more provider.
  const forged = [
    provider('oidc-b', EVIL_ISSUER),
    provider('oidc-extra', EVIL_ISSUER)
  ]
  const ATTACK = `/browser/?discoveryURL=${encodeURIComponent('http://evil.test:7474/')}`
  const issuers = (data: any) =>
    (data?.SSOProviders ?? []).map(({ issuer }: any) => issuer)

  beforeEach(() => {
    openConnection.mockReset()
    nock.cleanAll()
    // The serving server (not B) lists its own provider.
    nock('http://localhost')
      .get('/')
      .reply(200, {
        bolt_routing: REAL,
        auth_config: {
          oidc_providers: [provider('oidc-own', 'https://idp.test/realms/own')]
        }
      })
      .persist()
    // B's own discovery, served on its Bolt port.
    nock('http://b.test:7687')
      .get('/')
      .reply(200, { bolt_routing: B, auth_config: { oidc_providers: [bOwn] } })
      .persist()
    nock('http://evil.test:7474')
      .get('/')
      .reply(200, { bolt_routing: B, auth_config: { oidc_providers: forged } })
      .persist()
  })

  test('the remembered server reconnected on its own offers only its own providers after a disconnect', async () => {
    openConnection.mockResolvedValue(undefined)
    const browser = startBrowser(ATTACK, {
      saved: { ...savedConnection, host: B }
    })
    expect(await browser.ended).toBe(connections.STARTUP_CONNECTION_SUCCESS)
    browser.store.dispatch(connections.disconnectAction(ID))
    const shown = connections.getConnectionData(browser.store.getState(), ID)
    expect(shown?.host).toBe(B)
    expect(issuers(shown)).toEqual([OWN_ISSUER])
    expect(JSON.stringify(browser.store.getState().connections)).not.toContain(
      'evil.test'
    )
  })

  test.each([
    ['carries no server (planted, or stored by an older Browser)', undefined],
    ['was accepted for another server', 'neo4j://evil.test:7687'],
    [
      'was accepted for an encrypted connection to the same server',
      'neo4j+s://b.test:7687'
    ]
  ])(
    'a provider list restored from local storage that %s is not offered',
    async (_case, SSOProvidersFor) => {
      openConnection.mockResolvedValue(undefined)
      const browser = startBrowser('/browser/', {
        saved: {
          ...savedConnection,
          host: B,
          SSOProviders: forged,
          SSOProvidersFor
        } as any
      })
      // Checked as restored, before discovery has answered.
      const shown = connections.getConnectionData(browser.store.getState(), ID)
      expect(shown?.host).toBe(B)
      expect(issuers(shown)).toEqual([])
      await browser.ended
    }
  )

  test('a provider list restored from local storage for its own server is kept', async () => {
    openConnection.mockResolvedValue(undefined)
    const browser = startBrowser('/browser/', {
      saved: {
        ...savedConnection,
        host: B,
        SSOProviders: [bOwn],
        SSOProvidersFor: B
      } as any
    })
    const shown = connections.getConnectionData(browser.store.getState(), ID)
    expect(issuers(shown)).toEqual([OWN_ISSUER])
    await browser.ended
  })

  test('the first form for a remembered single sign-on server without a session offers only its own providers', async () => {
    openConnection.mockResolvedValue(undefined)
    const browser = startBrowser(ATTACK, {
      saved: {
        ...savedConnection,
        host: B,
        username: 'someone',
        password: '',
        authenticationMethod: SSO
      } as any
    })
    expect(await browser.ended).toBe(connections.STARTUP_CONNECTION_FAILED)
    expect(openConnection).not.toHaveBeenCalled()
    const shown = connections.getConnectionData(browser.store.getState(), ID)
    expect(shown?.host).toBe(B)
    expect(issuers(shown)).toEqual([OWN_ISSUER])
    expect(JSON.stringify(browser.store.getState().connections)).not.toContain(
      'evil.test'
    )
  })
})
