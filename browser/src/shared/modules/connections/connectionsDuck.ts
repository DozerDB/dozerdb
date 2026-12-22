/*
 * Copyright (c) "Neo4j"
 * Neo4j Sweden AB [http://neo4j.com]
 *
 * This file is part of Neo4j.
 *
 * Neo4j is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
import { authLog } from 'neo4j-client-sso'
import Rx from 'rxjs/Rx'

import bolt from 'services/bolt/bolt'
import {
  TokenExpiredDriverError,
  UnauthorizedDriverError,
  isBoltConnectionErrorCode
} from 'services/bolt/boltConnectionErrors'
import { NATIVE, NO_AUTH, SSO } from 'services/bolt/boltHelpers'
import {
  clearSsoSession,
  hasSsoSession,
  refreshSsoSession,
  sameBoltServer,
  sameCredentialServer,
  SsoSessionEnded,
  ssoSessionGeneration
} from 'shared/services/sso/ssoSession'
import { belongsTo, withOwnProviders } from 'shared/services/sso/providerOrigin'
import { GlobalState } from 'shared/globalState'
import { APP_START, USER_CLEAR, inDesktop } from 'shared/modules/app/appDuck'
import { executeSystemCommand } from 'shared/modules/commands/commandsDuck'
import * as discovery from 'shared/modules/discovery/discoveryDuck'
import {
  NEO4J_CLOUD_DOMAINS,
  getConnectionTimeout,
  getInitCmd,
  getPlayImplicitInitCommands
} from 'shared/modules/settings/settingsDuck'
import { isCloudHost } from 'shared/services/utils'
import { isError } from 'shared/utils/typeguards'
import { fetchMetaData } from '../dbMeta/dbMetaDuck'
import forceResetPasswordQueryHelper, {
  MultiDatabaseNotSupportedError
} from './forceResetPasswordQueryHelper'

export const NAME = 'connections'
export const SET_ACTIVE = 'connections/SET_ACTIVE'
export const SELECT = 'connections/SELECT'
export const REMOVE = 'connections/REMOVE'
export const MERGE = 'connections/MERGE'
export const CONNECT = 'connections/CONNECT'
export const DISCONNECT = 'connections/DISCONNECT'
export const SILENT_DISCONNECT = 'connections/SILENT_DISCONNECT'
export const STARTUP_CONNECTION_SUCCESS =
  'connections/STARTUP_CONNECTION_SUCCESS'
export const STARTUP_CONNECTION_FAILED = 'connections/STARTUP_CONNECTION_FAILED'
export const CONNECTION_SUCCESS = 'connections/CONNECTION_SUCCESS'
export const DISCONNECTION_SUCCESS = 'connections/DISCONNECTION_SUCCESS'
export const FORCE_CHANGE_PASSWORD = 'connections/FORCE_CHANGE_PASSWORD'
export const LOST_CONNECTION = 'connections/LOST_CONNECTION'
export const UPDATE_CONNECTION_STATE = 'connections/UPDATE_CONNECTION_STATE'
export const UPDATE_RETAIN_CREDENTIALS = `connections/UPDATE_RETAIN_CREDENTIALS`
export const UPDATE_AUTH_ENABLED = `connections/UPDATE_AUTH_ENABLED`
export const SWITCH_CONNECTION = `connections/SWITCH_CONNECTION`
export const SWITCH_CONNECTION_SUCCESS = `connections/SWITCH_CONNECTION_SUCCESS`
export const SWITCH_CONNECTION_FAILED = `connections/SWITCH_CONNECTION_FAILED`
export const INITIAL_SWITCH_CONNECTION_FAILED = `connections/INITIAL_SWITCH_CONNECTION_FAILED`
export const VERIFY_CREDENTIALS = `connections/VERIFY_CREDENTIALS`
export const USE_DB = `connections/USE_DB`
export const CONNECTED_BY_USER = `connections/CONNECTED_BY_USER`

export const DISCONNECTED_STATE = 0
export const CONNECTED_STATE = 1
export const PENDING_STATE = 2
export const CONNECTING_STATE = 3

export type ConnectionReduxState = {
  allConnectionIds: string[]
  connectionsById: Record<string, Connection>
  activeConnection: string | null
  connectionState: ConnectionState
  lastUpdate: number
  useDb: string | null
  lastUseDb: string | null
}
export type ConnectionState =
  | typeof DISCONNECTED_STATE
  | typeof CONNECTED_STATE
  | typeof PENDING_STATE
  | typeof CONNECTING_STATE

export type AuthenticationMethod = typeof NATIVE | typeof NO_AUTH | typeof SSO
const onlyValidConnId = discovery.CONNECTION_ID
// we only use one connection, but can't update the redux state
// to match that fact until we've merged proper single sign on
// and sandbox can use that instead of their fork
export type Connection = {
  username: string
  password: string
  id: typeof onlyValidConnId
  db: string | null
  host: string | null
  authEnabled: boolean
  authenticationMethod: AuthenticationMethod
  requestedUseDb?: string
  restApi?: string
  SSOError?: string
  SSOProviders?: SSOProvider[]
  // The Bolt server whose own discovery listed SSOProviders (see providerOrigin).
  SSOProvidersFor?: string
  attemptSSOLogin?: boolean
  // The host came from a link (dbms, connectURL or discoveryURL) and the user has not connected to it yet:
  // until then local storage keeps the connection remembered before the link, unchanged, or none.
  linkHost?: { remembered: Connection | null }
}

/** The connection local storage remembers: the one before a pending link's server, or the connection itself. */
export function rememberedConnection(
  connection: Connection
): Connection | null {
  return connection.linkHost ? connection.linkHost.remembered : connection
}

export const initialState: ConnectionReduxState = {
  allConnectionIds: [],
  connectionsById: {},
  activeConnection: null,
  connectionState: DISCONNECTED_STATE,
  lastUpdate: 0,
  useDb: null,
  lastUseDb: null
}
/**
 * Selectors
 */
export function getConnection(
  state: GlobalState,
  id: string
): Connection | null {
  return (
    getConnections(state).find(
      connection => connection && connection.id === id
    ) || null
  )
}

export function getLastUseDb(state: GlobalState): string | null {
  return (state[NAME] || {}).lastUseDb
}

export function getUseDb(state: GlobalState): string | null {
  return (state[NAME] || {}).useDb
}

export function getConnections(state: GlobalState): Connection[] {
  return Object.values(state[NAME].connectionsById)
}

export function getConnectionState(state: GlobalState): ConnectionState {
  return state[NAME].connectionState || initialState.connectionState
}

export function getLastConnectionUpdate(state: GlobalState): number {
  return state[NAME].lastUpdate || initialState.lastUpdate
}

export function isConnected(state: GlobalState): boolean {
  return getConnectionState(state) === CONNECTED_STATE
}

export function getActiveConnection(state: GlobalState): string | null {
  return state[NAME].activeConnection || initialState.activeConnection
}

export function getActiveConnectionData(state: GlobalState): Connection | null {
  if (!state[NAME].activeConnection) return null
  return getConnectionData(state, state[NAME].activeConnection)
}

export function getAuthEnabled(state: GlobalState): boolean {
  const data = getConnectionData(state, state[NAME].activeConnection)
  return data?.authEnabled ?? true
}

export function getConnectedHost(state: GlobalState): string | null {
  const data = getConnectionData(state, state[NAME].activeConnection)
  return data?.host ?? null
}

export function isConnectedAuraHost(state: GlobalState): boolean {
  const host = getConnectedHost(state)
  return host ? isCloudHost(host, NEO4J_CLOUD_DOMAINS) : false
}

export function getConnectionData(
  state: GlobalState,
  id: string | null
): Connection | null {
  if (!id) return null

  const data = state[NAME].connectionsById[id]
  if (typeof data === 'undefined') return null

  data.db = getUseDb(state)

  if (data.username && data.password) {
    return data
  }
  const memory = memoryCredentialsFor(data.host)
  if (memory?.username && memory.password) {
    return { ...data, username: memory.username, password: memory.password }
  }

  return {
    ...data,
    username: data.username || memory?.username || ''
  }
}

const removeConnectionHelper = (
  state: ConnectionReduxState
): ConnectionReduxState => {
  // Since we only have one connection
  // deleting on is the same as deleting them all
  //We can only have

  return {
    ...state,
    allConnectionIds: [],
    connectionsById: {}
  }
}

/**
 * A remembered password belongs to the server (host, port and encryption) and the user it was entered for. An
 * update that names another server or user without bringing its own password therefore leaves no password, and
 * a username is not carried to another server: Browser never sends a stored credential anywhere else on its own.
 */
function keepCredentialsBound(
  current: Connection | undefined,
  update: Partial<Connection>,
  merged: Connection
): Connection {
  if (!current || update.password) return merged
  const otherServer =
    merged.host !== current.host &&
    !sameCredentialServer(current.host, merged.host)
  if (!otherServer && merged.username === current.username) return merged
  return {
    ...merged,
    password: '',
    username: otherServer && !update.username ? '' : merged.username
  }
}

const mergeConnectionHelper = (
  state: ConnectionReduxState,
  connection: Connection
): ConnectionReduxState => {
  const { connectionsById } = state
  const currentConnection = connectionsById[onlyValidConnId]
  // Only valid connection we keep now is $$discovery so all
  // merges must result in this state
  return {
    ...state,
    connectionsById: {
      [onlyValidConnId]: withOwnProviders(
        keepCredentialsBound(currentConnection, connection, {
          ...currentConnection,
          ...connection,
          id: onlyValidConnId
        }),
        currentConnection
      )
    },
    allConnectionIds: [onlyValidConnId]
  }
}

const updateAuthEnabledHelper = (
  state: ConnectionReduxState,
  authEnabled: boolean
): ConnectionReduxState => {
  const connectionId = state.activeConnection
  if (!connectionId) return state // no connection to update

  const updatedConnection = {
    ...state.connectionsById[connectionId],
    authEnabled
  }

  if (!authEnabled) {
    updatedConnection.username = ''
    updatedConnection.password = ''
  }

  const updatedConnectionByIds = {
    ...state.connectionsById
  }
  updatedConnectionByIds[connectionId] = updatedConnection

  return {
    ...state,
    connectionsById: updatedConnectionByIds
  }
}

// The user connected on the form: the server they connected to is the one local storage remembers.
function confirmUserConnection(
  state: ConnectionReduxState,
  connection: Connection
): ConnectionReduxState {
  const merged = mergeConnectionHelper(state, connection)
  // No longer a pending link: the connection itself is the remembered one.
  const confirmed = { ...merged.connectionsById[onlyValidConnId] }
  delete confirmed.linkHost
  return {
    ...merged,
    connectionsById: { [onlyValidConnId]: confirmed }
  }
}

// An explicit disconnect forgets the password, including one kept for the server remembered before a link.
function forgetPasswords(state: ConnectionReduxState): ConnectionReduxState {
  const connection = state.connectionsById[onlyValidConnId]
  const remembered = connection?.linkHost?.remembered
  if (!remembered) return state
  return {
    ...state,
    connectionsById: {
      [onlyValidConnId]: {
        ...connection,
        linkHost: { remembered: { ...remembered, password: '' } }
      }
    }
  }
}

// Local var: credentials kept in memory only (retention off), with the server they were entered for
let memoryCredentials: {
  host: string | null
  username: string
  password: string
} | null = null

// Credentials kept in memory only belong to the server they were entered for.
function memoryCredentialsFor(host: string | null) {
  return memoryCredentials &&
    (memoryCredentials.host === host ||
      sameCredentialServer(memoryCredentials.host, host))
    ? memoryCredentials
    : null
}

// Reducer
export default function (state = initialState, action: any) {
  switch (action.type) {
    case APP_START:
      return {
        ...initialState,
        ...state,
        // Restored from local storage: a provider list is kept only for the server it was accepted for.
        connectionsById: Object.fromEntries(
          Object.entries(state.connectionsById ?? {}).map(
            ([id, connection]) => [id, withOwnProviders(connection)]
          )
        ),
        useDb: initialState.useDb,
        connectionState: DISCONNECTED_STATE
      }
    case SET_ACTIVE:
      let cState = CONNECTED_STATE
      if (!action.connectionId) cState = DISCONNECTED_STATE
      return {
        ...state,
        activeConnection: action.connectionId,
        connectionState: cState,
        lastUpdate: Date.now()
      }
    case CONNECT:
      return {
        ...state,
        activeConnection: onlyValidConnId,
        connectionState: CONNECTING_STATE,
        lastUpdate: Date.now()
      }
    case REMOVE:
      return removeConnectionHelper(state)
    case MERGE:
      return mergeConnectionHelper(state, action.connection)
    case CONNECTED_BY_USER:
      return confirmUserConnection(state, action.connection)
    case DISCONNECT:
      return forgetPasswords(state)
    case UPDATE_CONNECTION_STATE:
      return {
        ...state,
        connectionState: action.state,
        lastUpdate: Date.now()
      }
    case UPDATE_AUTH_ENABLED:
      return updateAuthEnabledHelper(state, action.authEnabled)
    case USE_DB:
      const { useDb } = action
      let lastUseDb = useDb
      if (useDb === null) {
        lastUseDb = state.useDb || state.lastUseDb
      }
      return { ...state, lastUseDb, useDb }
    case USER_CLEAR:
      return initialState
    default:
      return state
  }
}

// Actions
export const selectConnection = (id: any) => {
  return {
    type: SELECT,
    connectionId: id
  }
}

export const setActiveConnection = (id: any, silent = false) => {
  return {
    type: SET_ACTIVE,
    connectionId: id,
    silent
  }
}
export const updateConnection = (connection: any) => {
  return {
    type: MERGE,
    connection
  }
}

/** The user connected on the connect form with these details: they become the remembered connection. */
export const connectedByUser = (connection: Partial<Connection>) => ({
  type: CONNECTED_BY_USER,
  connection
})

export const disconnectAction = (id: string = discovery.CONNECTION_ID) => {
  return {
    type: DISCONNECT,
    id
  }
}

export const updateConnectionState = (state: any) => ({
  state,
  type: UPDATE_CONNECTION_STATE
})

export const onLostConnection = (dispatch: any) => (e: any) => {
  dispatch({ type: LOST_CONNECTION, error: e })
}

export const setRetainCredentials = (shouldRetain: any) => {
  return {
    type: UPDATE_RETAIN_CREDENTIALS,
    shouldRetain
  }
}

export const setAuthEnabled = (authEnabled: any) => {
  return {
    type: UPDATE_AUTH_ENABLED,
    authEnabled
  }
}

export const useDb = (db: any = null) => ({ type: USE_DB, useDb: db })

export const resetUseDb = () => ({ type: USE_DB, useDb: null })

// Epics
export const useDbEpic = (action$: any, store: any) =>
  action$
    .ofType(USE_DB)
    .do((action: any) => {
      bolt.useDb(action.useDb)
      if (action.useDb) {
        store.dispatch(fetchMetaData())
      }
    })
    .ignoreElements()

export const connectEpic = (action$: any, store: any) =>
  action$.ofType(CONNECT).mergeMap(async (action: any) => {
    if (!action.$$responseChannel) return Rx.Observable.of(null)
    memoryCredentials = null
    bolt.closeConnection()
    await new Promise<void>(resolve => setTimeout(() => resolve(), 2000))
    return bolt
      .openConnection(action, {
        connectionTimeout: getConnectionTimeout(store.getState())
      })
      .then(async () => {
        // we know we can reach the server but when connecting via the form
        // we need to make sure the initial credentails have been changed
        const supportsMultiDb = await bolt.hasMultiDbSupport()
        try {
          await bolt.backgroundWorkerlessRoutedRead(
            supportsMultiDb ? 'SHOW DATABASES' : 'call db.indexes()',
            { useDb: supportsMultiDb ? 'SYSTEM' : undefined },
            store
          )
        } catch (error) {
          const e: any = error
          // if we got a connection error throw, otherwise continue
          if (!e.code || isBoltConnectionErrorCode(e.code)) {
            throw e
          }
        }

        if (action.requestedUseDb) {
          store.dispatch(
            updateConnection({
              id: action.id,
              requestedUseDb: action.requestedUseDb
            })
          )
        }
        return {
          type: action.$$responseChannel,
          success: true
        }
      })
      .catch(e => {
        if (!action.noResetConnectionOnFail) {
          store.dispatch(setActiveConnection(null))
        }
        return {
          type: action.$$responseChannel,
          success: false,
          error: e
        }
      })
  })

export const verifyConnectionCredentialsEpic = (action$: any) => {
  return action$.ofType(VERIFY_CREDENTIALS).mergeMap((action: any) => {
    if (!action.$$responseChannel) return Rx.Observable.of(null)
    return bolt
      .directConnect(action, {}, undefined)
      .then(driver => {
        driver.close()
        return { type: action.$$responseChannel, success: true }
      })
      .catch(e => {
        return { type: action.$$responseChannel, success: false, error: e }
      })
  })
}
export type DiscoverableData = {
  username?: string
  password?: string
  requestedUseDb?: string
  restApi?: string
  supportsMultiDb?: boolean
  host?: string
  encrypted?: string
  hasForceUrl?: boolean
  hasDiscoveryUrl?: boolean
  SSOError?: string
  attemptSSOLogin?: boolean
  SSOProviders?: SSOProvider[]
  SSOProvidersFor?: string
  neo4jVersion?: string
  authenticationMethod?: AuthenticationMethod
}
export type SSOProvider = {
  id: string
  name: string
  auth_flow: string
  params: {
    client_id: string
    redirect_uri?: string
    response_type: string
    scope: string
  }
  auth_endpoint?: string
  token_endpoint?: string
  well_known_discovery_uri?: string
  issuer?: string
  auth_params?: Record<string, string>
  token_params?: Record<string, string>
  config?: Record<string, string>
  visible: boolean
}

export type DiscoverDataAction = {
  type: typeof discovery.DONE
  discovered?: DiscoverableData
}

function shouldTryAutoconnecting(conn: Connection | null): boolean {
  // A single sign-on connection has no password: its credential is the in-memory session.
  return Boolean(
    conn &&
      conn.authenticationMethod !== NO_AUTH &&
      conn.host &&
      conn.username &&
      (conn.authenticationMethod === SSO ? hasSsoSession() : conn.password)
  )
}

// Whether discovery's single sign-on providers (and its error text) are for the saved connection's server: a list
// only when it was accepted for that server (providerOrigin), an empty list (Neo4j's reset) when discovery names
// that server or none.
function discoveryListsProvidersFor(
  saved: Connection | null,
  discovered: DiscoverableData | undefined
): boolean {
  if (!saved?.host) return true
  if (discovered?.SSOProviders?.length) return belongsTo(saved.host, discovered)
  return !discovered?.host || sameBoltServer(discovered.host, saved.host)
}

export const startupConnectEpic = (action$: any, store: any) => {
  return action$
    .ofType(discovery.DONE)
    .do(() => store.dispatch(resetUseDb()))
    .mergeMap(async ({ discovered }: DiscoverDataAction) => {
      const connectionTimeout = getConnectionTimeout(store.getState())
      const savedConnection = getConnection(
        store.getState(),
        discovery.CONNECTION_ID
      )
      // Update the single sign-on providers, but only with those the saved connection's own server lists: a
      // link's discovery URL can name another server, whose providers must never be offered for this one.
      if (discoveryListsProvidersFor(savedConnection, discovered)) {
        store.dispatch(
          discovery.updateDiscoveryConnection({
            SSOProviders: discovered?.SSOProviders || [],
            SSOProvidersFor: discovered?.SSOProvidersFor,
            SSOError: discovered?.SSOError
          })
        )
      }

      if (
        // With a force url or a fresh single sign-on, don't try old connection data
        !(
          discovered &&
          (discovered.hasForceUrl || discovered.attemptSSOLogin)
        ) &&
        shouldTryAutoconnecting(savedConnection)
      ) {
        try {
          await bolt.openConnection(
            savedConnection!,
            { connectionTimeout },
            onLostConnection(store.dispatch)
          )
          store.dispatch(setActiveConnection(discovery.CONNECTION_ID))
          authLog(
            'Neo4j Browser successfully connected to Neo4j Server with stored credentials'
          )
          return { type: STARTUP_CONNECTION_SUCCESS }
        } catch {}
      }

      // merge with discovery data if we have any and try again
      if (discovered) {
        // A server named by a link is not remembered in local storage until the user connects to it.
        const linkMarker =
          discovered.hasForceUrl || discovered.hasDiscoveryUrl
            ? {
                linkHost: savedConnection?.linkHost ?? {
                  remembered: savedConnection
                }
              }
            : {}
        store.dispatch(
          discovery.updateDiscoveryConnection({ ...discovered, ...linkMarker })
        )
        authLog(
          `discovered these SSO providers: ${JSON.stringify(
            discovered.SSOProviders
          )}`
        )
        const connUpdatedWithDiscovery = getConnection(
          store.getState(),
          discovery.CONNECTION_ID
        )

        if (shouldTryAutoconnecting(connUpdatedWithDiscovery)) {
          // Try connecting

          if (discovered.attemptSSOLogin) {
            authLog(
              'Attempting to establish SSO connection to Neo4j with assembled credentials.'
            )
          }
          return new Promise(resolve => {
            // Try to connect with stored creds
            bolt
              .openConnection(
                connUpdatedWithDiscovery!,
                { connectionTimeout },
                onLostConnection(store.dispatch)
              )
              .then(() => {
                store.dispatch(setActiveConnection(discovery.CONNECTION_ID))
                if (discovered.attemptSSOLogin) {
                  authLog('SSO Connection to Neo4j successfully established.')
                }
                resolve({ type: STARTUP_CONNECTION_SUCCESS })
              })
              .catch(() => {
                if (discovered.attemptSSOLogin) {
                  clearSsoSession()
                  authLog(
                    'SSO Connection to Neo4j failed, although the client side SSO flow succeeded. Server side logs (security.log or debug.log) may contain more information.'
                  )
                }
                store.dispatch(setActiveConnection(null))
                store.dispatch(
                  discovery.updateDiscoveryConnection({
                    username: '',
                    password: '',
                    SSOError: discovered.attemptSSOLogin
                      ? 'SSO token was not accepted by neo4j'
                      : undefined
                  })
                )
                resolve({ type: STARTUP_CONNECTION_FAILED })
              })
          })
        }
      }

      const currentConn = getConnection(
        store.getState(),
        discovery.CONNECTION_ID
      )
      // Otherwise fail autoconnect
      store.dispatch(setActiveConnection(null))
      store.dispatch(
        discovery.updateDiscoveryConnection({
          password: '',
          SSOError: discovered?.SSOError,
          authenticationMethod:
            discovered?.authenticationMethod ??
            ((currentConn?.SSOProviders?.length ?? 0) > 1
              ? SSO
              : currentConn?.authenticationMethod)
        })
      )
      return Promise.resolve({ type: STARTUP_CONNECTION_FAILED })
    })
}

export const startupConnectionSuccessEpic = (action$: any, store: any) => {
  return action$
    .ofType(STARTUP_CONNECTION_SUCCESS)
    .do(() => {
      if (getPlayImplicitInitCommands(store.getState())) {
        store.dispatch(executeSystemCommand(`:server status`))
        store.dispatch(executeSystemCommand(getInitCmd(store.getState())))
      }
    })
    .ignoreElements()
}
export const startupConnectionFailEpic = (action$: any, store: any) => {
  return action$
    .ofType(STARTUP_CONNECTION_FAILED)
    .do(() => {
      store.dispatch(executeSystemCommand(`:server connect`))
    })
    .ignoreElements()
}

let lastActiveConnectionId: string | null = null
export const detectActiveConnectionChangeEpic = (action$: any) => {
  return action$.ofType(SET_ACTIVE).mergeMap((action: any) => {
    if (lastActiveConnectionId === action.connectionId) {
      return Rx.Observable.never()
    } // no change
    lastActiveConnectionId = action.connectionId
    if (!action.connectionId && !action.silent) {
      // Non silent disconnect
      return Rx.Observable.of({ type: DISCONNECTION_SUCCESS })
    } else if (!action.connectionId && action.silent) {
      // Silent disconnect
      return Rx.Observable.never()
    }
    return Rx.Observable.of({ type: CONNECTION_SUCCESS }) // connect
  })
}
export const disconnectEpic = (action$: any, store: any) => {
  return (
    action$
      .ofType(DISCONNECT)
      .merge(action$.ofType(USER_CLEAR))
      // A disconnect ends the single sign-on session too, whoever asked for it: its tokens and any renewal in
      // flight. It does not sign the user out at the identity provider.
      .do(() => clearSsoSession())
      .do(() => bolt.closeConnection())
      .do(() => store.dispatch(resetUseDb()))
      .do((action: any) => {
        if (memoryCredentials)
          memoryCredentials = { ...memoryCredentials, password: '' }
        store.dispatch(updateConnection({ id: action.id, password: '' }))
      })
      .map(() => setActiveConnection(null))
  )
}
export const silentDisconnectEpic = (action$: any, store: any) => {
  return action$
    .ofType(SILENT_DISCONNECT)
    .do(() => bolt.closeConnection())
    .do(() => store.dispatch(resetUseDb()))
    .mapTo(setActiveConnection(null, true))
}
export const disconnectSuccessEpic = (action$: any, store: any) => {
  return action$
    .ofType(DISCONNECTION_SUCCESS)
    .do(() => store.dispatch(resetUseDb()))
    .mapTo(executeSystemCommand(':server connect'))
}

/** Lost-connection reports within this time of one that started a recovery start no further one. */
export const LOST_CONNECTION_THROTTLE_MS = 5000

/** What the connect form says when a single sign-on session could not be kept, so that the user signs in again. */
export const SSO_SESSION_ENDED_TEXT =
  'Your single sign-on session ended: its access token expired and could not be renewed, or the database refused the renewed one. Sign in again.'

export const connectionLostEpic = (action$: any, store: any) =>
  action$
    .ofType(LOST_CONNECTION)
    // Only retry outside desktop and if we're supposed to be connected
    .filter(() => !inDesktop(store.getState()) && isConnected(store.getState()))
    .throttleTime(LOST_CONNECTION_THROTTLE_MS)
    .do(() => store.dispatch(updateConnectionState(PENDING_STATE)))
    .mergeMap((action: any) => {
      authLog('Detected loss of connectitivity, attempting to recover')
      // The recovery belongs to the connection and the sign-in it started for. A disconnect, another connect or
      // another sign-in in the meantime ends it: it then neither reconnects nor closes what the user has now.
      let sso = ssoSessionGeneration()
      let epoch = bolt.connectionEpoch()
      const current = () =>
        epoch === bolt.connectionEpoch() && sso === ssoSessionGeneration()
      const ABANDONED = 'connections/RECOVERY_ABANDONED'
      const SSO_ENDED = 'connections/SSO_SESSION_ENDED'
      // At most one renewal per recovery: a renewed token that is expired or refused again ends the session
      // rather than renewing again, and an authorization denial never gets here.
      let renewed = false
      const renew = async (): Promise<boolean> => {
        if (renewed || !hasSsoSession()) return false
        renewed = true
        try {
          const credentials = await refreshSsoSession()
          if (!current()) return false
          store.dispatch(discovery.updateDiscoveryConnection(credentials))
          authLog('Successfully refreshed token, attempting to reconnect')
          return true
        } catch (e) {
          authLog(`Failed to refresh token: ${e}`)
          // Invariant (pinned in pkceFlow.test.ts, "every failed renewal ends its own session"): every failure of
          // refreshSsoSession other than SsoSessionEnded has cleared the session it renewed, and SsoSessionEnded
          // means another sign-in or a disconnect overtook it. Only the first ended this recovery's own session,
          // so only then does the recovery adopt the new generation, and only while no other session exists:
          // a failure that left a newer sign-in in place must abandon the recovery, never end that sign-in.
          if (
            !(e instanceof SsoSessionEnded) &&
            !hasSsoSession() &&
            epoch === bolt.connectionEpoch()
          )
            sso = ssoSessionGeneration()
          return false
        }
      }
      return (
        Rx.Observable.of(1)
          .mergeMap(() => {
            return new Promise(async (resolve, reject) => {
              if (!current()) return resolve({ type: ABANDONED })
              const authFailure = (code: string) =>
                code === TokenExpiredDriverError ||
                code === UnauthorizedDriverError
              const isSso =
                getActiveConnectionData(store.getState())
                  ?.authenticationMethod === SSO
              if (action.error.code === TokenExpiredDriverError && !renewed) {
                authLog(
                  'Detected access token expiry, starting refresh attempt'
                )
                if (isSso && !(await renew()))
                  return resolve({ type: current() ? SSO_ENDED : ABANDONED })
              }
              const connection = getActiveConnectionData(store.getState())
              if (!current()) return resolve({ type: ABANDONED })
              if (!connection) return reject('No connection object found')

              bolt
                .directConnect(
                  connection,
                  {
                    connectionTimeout: getConnectionTimeout(store.getState())
                  },
                  () =>
                    setTimeout(
                      () => reject(new Error('Couldnt reconnect. Lost.')),
                      5000
                    )
                )
                .then(probe => {
                  probe?.close?.()
                  if (!current()) return resolve({ type: ABANDONED })
                  bolt.closeConnection()
                  // This recovery's own close: the reconnect below belongs to it.
                  epoch = bolt.connectionEpoch()
                  bolt
                    .openConnection(
                      connection,
                      {
                        connectionTimeout: getConnectionTimeout(
                          store.getState()
                        )
                      },
                      onLostConnection(store.dispatch)
                    )
                    .then(() => {
                      if (!current()) return resolve({ type: ABANDONED })
                      authLog('Connection recovered successfully.')
                      store.dispatch(updateConnectionState(CONNECTED_STATE))
                      resolve({ type: 'Success' })
                    })
                    .catch(() => reject(new Error('Error on connect')))
                })
                .catch(async e => {
                  if (!current()) return resolve({ type: ABANDONED })
                  if (authFailure(e?.code) && isSso) {
                    // An access token that expired without the error saying so, or a renewed one the database
                    // refuses: renew once, then give up.
                    authLog(
                      'Client was unauthorized, could be due to access token expiry, starting refresh attempt'
                    )
                    if (await renew())
                      return reject(new Error('Try again with new token'))
                    return resolve({ type: current() ? SSO_ENDED : ABANDONED })
                  }
                  if (e?.code === UnauthorizedDriverError) {
                    // Don't retry if auth failed
                    authLog(
                      'Client was unauthorized, stopping reconnection attempts'
                    )
                    return resolve({ type: e.code })
                  }
                  setTimeout(
                    () => reject(new Error('Couldnt reconnect.')),
                    5000
                  )
                })
            })
          })
          .retry(10)
          .catch((): Rx.Observable<{ type: string } | null> => {
            if (!current()) return Rx.Observable.of({ type: ABANDONED })
            bolt.closeConnection()
            store.dispatch(setActiveConnection(null))
            authLog('Failed to recover connectivity.')
            return Rx.Observable.of(null)
          })
          // It can be resolved for a number of reasons:
          // 1. Connection successful
          // 2. Auth failure
          // 3. The single sign-on session could not be kept
          // 4. Abandoned: the user disconnected, connected or signed in again meanwhile
          .do((res: any) => {
            if (!res || res.type === 'Success' || res.type === ABANDONED) {
              return
            }
            if (res.type === SSO_ENDED) {
              authLog('Single sign-on session ended; sign in again.')
              clearSsoSession()
              bolt.closeConnection()
              store.dispatch(
                discovery.updateDiscoveryConnection({
                  SSOError: SSO_SESSION_ENDED_TEXT
                })
              )
              store.dispatch(setActiveConnection(null))
              return
            }
            // If no connection because of auth failure, close and unset active connection
            if (res.type === UnauthorizedDriverError) {
              bolt.closeConnection()
              store.dispatch(setActiveConnection(null))
            }
          })
          .map(() => Rx.Observable.of(null))
      )
    })
    .ignoreElements()

export const switchConnectionEpic = (action$: any, store: any) => {
  return action$
    .ofType(SWITCH_CONNECTION)
    .do(() => store.dispatch(updateConnectionState(PENDING_STATE)))
    .mergeMap((action: any) => {
      bolt.closeConnection()
      const connectionInfo = { id: discovery.CONNECTION_ID, ...action }
      store.dispatch(updateConnection(connectionInfo))
      return new Promise(resolve => {
        bolt
          .openConnection(
            action,
            { encrypted: action.encrypted },
            onLostConnection(store.dispatch)
          )
          .then(() => {
            store.dispatch(setActiveConnection(discovery.CONNECTION_ID))
            resolve({ type: SWITCH_CONNECTION_SUCCESS })
          })
          .catch(() => {
            store.dispatch(setActiveConnection(null))
            store.dispatch(
              discovery.updateDiscoveryConnection({
                username: 'neo4j',
                password: ''
              })
            )
            resolve({ type: SWITCH_CONNECTION_FAILED })
          })
      })
    })
}

export const switchConnectionSuccessEpic = (action$: any, store: any) => {
  return action$
    .ofType(SWITCH_CONNECTION_SUCCESS)
    .do(() => store.dispatch(updateConnectionState(CONNECTED_STATE)))
    .do(() => store.dispatch(fetchMetaData()))
    .mapTo(executeSystemCommand(':server switch success'))
}
export const switchConnectionFailEpic = (action$: any, store: any) => {
  return action$
    .ofType(SWITCH_CONNECTION_FAILED)
    .do(() => store.dispatch(updateConnectionState(DISCONNECTED_STATE)))
    .mapTo(executeSystemCommand(`:server switch fail`))
}
export const initialSwitchConnectionFailEpic = (action$: any, store: any) => {
  return action$
    .ofType(INITIAL_SWITCH_CONNECTION_FAILED)
    .do(() => {
      store.dispatch(updateConnectionState(DISCONNECTED_STATE))
      if (getPlayImplicitInitCommands(store.getState())) {
        store.dispatch(executeSystemCommand(`:server switch fail`))
      }
    })
    .ignoreElements()
}

export const retainCredentialsSettingsEpic = (action$: any, store: any) => {
  return action$
    .ofType(UPDATE_RETAIN_CREDENTIALS)
    .do((action: any) => {
      const connection = getActiveConnectionData(store.getState())
      if (!connection) {
        return
      }

      if (
        !action.shouldRetain &&
        connection &&
        (connection.username || connection.password)
      ) {
        memoryCredentials = {
          host: connection.host,
          username: connection.username,
          password: connection.password
        }
        connection.username = ''
        connection.password = ''
        return store.dispatch(updateConnection(connection))
      }
      const memory = connection && memoryCredentialsFor(connection.host)
      if (action.shouldRetain && memory?.username && memory.password) {
        connection.username = memory.username
        connection.password = memory.password
        memoryCredentials = null
        return store.dispatch(updateConnection(connection))
      }
    })
    .ignoreElements()
}

/**
 * Epic to handle a FORCE_CHANGE_PASSWORD event.
 *
 * We need this because this is the only case where we still
 * want to execute cypher even though we get an connection error back.
 *
 * Previously, we were attempting to read the version of Neo4j in state, falling
 * back to querying the database if it was not present. This was problematic, because
 * if the user was logging in for the first time, this request would fail since they
 * were not authorized to execute queries against the database.
 *
 * This problem was further compounded if the default (neo4j) database did not exist.
 *
 * In this approach, we simply attempt to change the password using current syntax,
 * falling back to the legacy DBMS function if this fails with a specific error message.
 */
export const handleForcePasswordChangeEpic = (some$: any) =>
  some$
    .ofType(FORCE_CHANGE_PASSWORD)
    .mergeMap(
      (
        action: Connection & { $$responseChannel: string; newPassword: string }
      ) => {
        if (!action.$$responseChannel) return Rx.Observable.of(null)

        return new Promise(resolve => {
          const resolveAction = (error?: Error | void) => {
            resolve({
              type: action.$$responseChannel,
              success: error === undefined,
              ...(error === undefined
                ? {
                    result: {
                      meta: action.host
                    }
                  }
                : {
                    error
                  })
            })
          }

          bolt
            .directConnect(
              action,
              {},
              undefined,
              false // Ignore validation errors
            )
            .then(async driver => {
              try {
                // Attempt to change the password using Cypher syntax
                const result = await forceResetPasswordQueryHelper
                  .executeAlterCurrentUserQuery(driver, action)
                  .then(resolveAction)
                  .catch(error => error)

                if (isError(result)) {
                  if (result instanceof MultiDatabaseNotSupportedError) {
                    // If we get a multi database not supported error,
                    // fall back to the legacy dbms function
                    await forceResetPasswordQueryHelper
                      .executeCallChangePasswordQuery(driver, action)
                      .then(resolveAction)
                      .catch(resolveAction)
                  } else {
                    // Otherwise, return the error for the UI to handle e.g. invalid password
                    resolveAction(result)
                  }
                }
              } finally {
                driver.close()
              }
            })
            .catch(resolveAction)
        })
      }
    )
