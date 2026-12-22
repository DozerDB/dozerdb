/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
import { AUTH_STORAGE_LOGS } from 'neo4j-client-sso'
import { applyMiddleware, combineReducers, createStore } from 'redux'
import { combineEpics, createEpicMiddleware } from 'redux-observable'

import connectionsReducer, * as connections from './connectionsDuck'
import { WEB } from 'shared/modules/app/appDuck'
import bolt from 'services/bolt/bolt'
import { NATIVE, SSO } from 'services/bolt/boltHelpers'
import {
  clearSsoSession,
  getSsoAuthToken,
  hasSsoSession,
  setSsoSession
} from 'shared/services/sso/ssoSession'
import {
  TokenExpiredDriverError,
  UnauthorizedDriverError,
  isBoltConnectionErrorCode
} from 'services/bolt/boltConnectionErrors'

// The connection lifecycle of the epics, with the database replaced by controllable answers and the identity
// provider by a controllable token endpoint. Each closeConnection starts a new connection epoch, as in bolt.ts.
jest.mock('services/bolt/bolt', () => {
  let epoch = 0
  return {
    closeConnection: jest.fn(() => {
      epoch++
    }),
    connectionEpoch: () => epoch,
    openConnection: jest.fn(),
    directConnect: jest.fn(),
    useDb: jest.fn()
  }
})

const ID = '$$discovery'
const HOST = 'neo4j+s://db.test:7687'
const ISSUER = 'https://idp.test/realms/dozer'
const TOKEN_ENDPOINT = `${ISSUER}/protocol/openid-connect/token`

const b64 = (value: unknown) =>
  Buffer.from(JSON.stringify(value))
    .toString('base64')
    .replace(/\+/g, '-')
    .replace(/\//g, '_')
    .replace(/=+$/, '')
const jwt = (claims: Record<string, unknown>) =>
  `${b64({ alg: 'RS256' })}.${b64(claims)}.c2lnbmF0dXJlLWNhbmFyeQ`
const access = (n: number, sub = 'subject-reader') =>
  jwt({ iss: ISSUER, sub, n, aud: 'dozerdb' })

const closeConnection = bolt.closeConnection as jest.Mock
const openConnection = bolt.openConnection as jest.Mock
const directConnect = bolt.directConnect as jest.Mock

function signedIn() {
  setSsoSession({
    accessToken: access(1),
    refreshToken: 'refresh-canary-1',
    providerId: 'oidc-fixture',
    issuer: ISSUER,
    clientId: 'dozer-browser',
    tokenEndpoint: TOKEN_ENDPOINT,
    tokenParams: {},
    subject: 'subject-reader',
    username: 'external_reader',
    boltHost: HOST
  })
}

type Renewal = { body: URLSearchParams }
/** The identity provider's token endpoint; each renewal is answered by `answer`, optionally held by `gate`. */
function tokenEndpoint(
  answer: (n: number) => { status: number; body: unknown },
  gate?: Promise<void>
) {
  const renewals: Renewal[] = []
  window.fetch = jest.fn(async (url: string, init: RequestInit) => {
    expect(url).toBe(TOKEN_ENDPOINT)
    renewals.push({ body: new URLSearchParams(String(init.body)) })
    const { status, body } = answer(renewals.length)
    if (gate) await gate
    return {
      ok: status >= 200 && status < 300,
      status,
      json: async () => body
    }
  }) as unknown as typeof fetch
  return renewals
}

const renewed = (n: number) => ({
  status: 200,
  body: {
    token_type: 'Bearer',
    access_token: access(n + 1),
    refresh_token: `refresh-canary-${n + 1}`
  }
})

function connectedStore(connection: Partial<connections.Connection>) {
  return createStore(
    combineReducers({
      connections: connectionsReducer,
      app: (s: any = { env: WEB }) => s,
      settings: (s: any = { connectionTimeout: 30 }) => s,
      meta: (s: any = {}) => s
    }),
    {
      connections: {
        ...connections.initialState,
        activeConnection: ID,
        connectionState: connections.CONNECTED_STATE,
        allConnectionIds: [ID],
        connectionsById: {
          [ID]: {
            id: ID,
            host: HOST,
            username: 'external_reader',
            password: '',
            authenticationMethod: SSO,
            attemptSSOLogin: true,
            ...connection
          } as connections.Connection
        }
      }
    } as any,
    applyMiddleware(
      createEpicMiddleware(
        combineEpics(
          connections.connectionLostEpic,
          connections.disconnectEpic,
          connections.detectActiveConnectionChangeEpic
        )
      )
    )
  )
}

const lost = (code: string) => ({
  type: connections.LOST_CONNECTION,
  error: { code }
})

async function until(condition: () => boolean, what: string) {
  const deadline = Date.now() + 3000
  while (!condition()) {
    if (Date.now() > deadline) throw new Error(`timed out: ${what}`)
    await new Promise(resolve => setTimeout(resolve, 10))
  }
}
const pause = (ms = 300) => new Promise(resolve => setTimeout(resolve, ms))

beforeEach(() => {
  clearSsoSession()
  window.sessionStorage.clear()
  closeConnection.mockClear()
  openConnection.mockReset()
  directConnect.mockReset()
  jest.spyOn(console, 'log').mockImplementation(() => undefined)
})

describe('single sign-on connection lifecycle', () => {
  test('an expired token is renewed once and the connection reopened with the renewed bearer', async () => {
    signedIn()
    const renewals = tokenEndpoint(renewed)
    directConnect.mockResolvedValue({ close: jest.fn() })
    openConnection.mockResolvedValue(undefined)
    const store = connectedStore({})
    store.dispatch(lost(TokenExpiredDriverError))
    await until(() => openConnection.mock.calls.length > 0, 'reconnect')
    await pause()
    expect(renewals.length).toBe(1)
    expect(renewals[0].body.get('grant_type')).toBe('refresh_token')
    expect(getSsoAuthToken()?.token).toBe(access(2))
    expect(openConnection).toHaveBeenCalledTimes(1)
    expect(connections.getConnectionState(store.getState())).toBe(
      connections.CONNECTED_STATE
    )
  })

  test('a token the database still refuses after one renewal ends the session instead of renewing again', async () => {
    signedIn()
    const renewals = tokenEndpoint(renewed)
    directConnect.mockRejectedValue({ code: UnauthorizedDriverError })
    const store = connectedStore({})
    store.dispatch(lost(UnauthorizedDriverError))
    await until(() => !hasSsoSession(), 'session ended')
    await pause()
    expect(renewals.length).toBe(1)
    expect(openConnection).not.toHaveBeenCalled()
    expect(connections.getActiveConnection(store.getState())).toBeNull()
  })

  test('an expired renewed token is not renewed again', async () => {
    signedIn()
    const renewals = tokenEndpoint(renewed)
    directConnect.mockRejectedValue({ code: TokenExpiredDriverError })
    const store = connectedStore({})
    store.dispatch(lost(TokenExpiredDriverError))
    await until(() => !hasSsoSession(), 'session ended')
    await pause()
    expect(renewals.length).toBe(1)
    expect(openConnection).not.toHaveBeenCalled()
    expect(connections.getActiveConnection(store.getState())).toBeNull()
  })

  test('a renewal the identity provider refuses ends the session once, without retrying', async () => {
    signedIn()
    const renewals = tokenEndpoint(() => ({
      status: 400,
      body: { error: 'invalid_grant' }
    }))
    const store = connectedStore({})
    store.dispatch(lost(TokenExpiredDriverError))
    await until(() => !hasSsoSession(), 'session ended')
    await pause()
    expect(renewals.length).toBe(1)
    expect(directConnect).not.toHaveBeenCalled()
    expect(openConnection).not.toHaveBeenCalled()
    expect(connections.getActiveConnection(store.getState())).toBeNull()
  })

  test('a disconnect during a renewal is final: the late renewal neither reconnects nor closes a newer connection', async () => {
    signedIn()
    let release: () => void = () => undefined
    const renewals = tokenEndpoint(
      renewed,
      new Promise<void>(resolve => (release = resolve))
    )
    directConnect.mockResolvedValue({ close: jest.fn() })
    openConnection.mockResolvedValue(undefined)
    const store = connectedStore({})
    store.dispatch(lost(TokenExpiredDriverError))
    await until(() => renewals.length === 1, 'renewal started')
    // The user disconnects, then connects again (here natively) before the renewal answers.
    store.dispatch(connections.disconnectAction(ID))
    await until(
      () => connections.getActiveConnection(store.getState()) === null,
      'disconnected'
    )
    store.dispatch(
      connections.updateConnection({ id: ID, authenticationMethod: NATIVE })
    )
    store.dispatch(connections.setActiveConnection(ID))
    store.dispatch(
      connections.updateConnectionState(connections.CONNECTED_STATE)
    )
    const closesBefore = closeConnection.mock.calls.length
    release()
    await pause(500)
    expect(hasSsoSession()).toBe(false)
    expect(getSsoAuthToken()).toBeNull()
    expect(openConnection).not.toHaveBeenCalled()
    expect(closeConnection.mock.calls.length).toBe(closesBefore)
    expect(connections.getActiveConnection(store.getState())).toBe(ID)
  })

  test('a recovery that outlives a disconnect never reconnects with the old connection', async () => {
    let reachable: () => void = () => undefined
    directConnect.mockReturnValue(
      new Promise(resolve => (reachable = () => resolve({ close: jest.fn() })))
    )
    openConnection.mockResolvedValue(undefined)
    const store = connectedStore({
      authenticationMethod: NATIVE,
      username: 'neo4j',
      password: 'remembered-canary',
      attemptSSOLogin: false
    })
    store.dispatch(lost('ServiceUnavailable'))
    await until(() => directConnect.mock.calls.length === 1, 'probe started')
    store.dispatch(connections.disconnectAction(ID))
    await until(
      () => connections.getActiveConnection(store.getState()) === null,
      'disconnected'
    )
    reachable()
    await pause(500)
    expect(openConnection).not.toHaveBeenCalled()
    expect(connections.getActiveConnection(store.getState())).toBeNull()
  })

  test('disconnecting ends the single sign-on session, whoever asks for it', async () => {
    signedIn()
    const store = connectedStore({})
    store.dispatch(connections.disconnectAction(ID))
    await until(() => !hasSsoSession(), 'session ended')
    expect(getSsoAuthToken()).toBeNull()
  })

  test('an authorization denial is not a lost connection and never starts a renewal', () => {
    expect(
      isBoltConnectionErrorCode('Neo.ClientError.Security.Forbidden')
    ).toBe(false)
    expect(isBoltConnectionErrorCode(TokenExpiredDriverError)).toBe(true)
  })

  test('the downloadable sign-in log never holds a token, after renewals and refusals alike', async () => {
    signedIn()
    tokenEndpoint(renewed)
    directConnect.mockResolvedValue({ close: jest.fn() })
    openConnection.mockResolvedValue(undefined)
    const store = connectedStore({})
    store.dispatch(lost(TokenExpiredDriverError))
    await until(() => openConnection.mock.calls.length > 0, 'reconnect')
    tokenEndpoint(() => ({ status: 400, body: { error: 'invalid_grant' } }))
    // A second loss report starts a recovery only after the throttle of the first.
    await pause(connections.LOST_CONNECTION_THROTTLE_MS + 100)
    store.dispatch(lost(TokenExpiredDriverError))
    await until(() => !hasSsoSession(), 'session ended')
    const log = window.sessionStorage.getItem(AUTH_STORAGE_LOGS) || ''
    expect(log).toMatch(/refresh/i)
    for (const secret of [
      access(1),
      access(2),
      'refresh-canary-1',
      'refresh-canary-2',
      'c2lnbmF0dXJlLWNhbmFyeQ'
    ])
      expect(log).not.toContain(secret)
  }, 15000)
})
