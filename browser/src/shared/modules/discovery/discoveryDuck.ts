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
import { URL } from 'whatwg-url'
import { authLog } from 'neo4j-client-sso'

import { getAndMergeDiscoveryData } from './discoveryHelpers'
import {
  hostingProvidersFor,
  mergedProviders,
  providersFor
} from 'shared/services/sso/providerOrigin'
import { generateBoltUrl } from 'services/boltscheme.utils'
import { SSO } from 'services/bolt/boltHelpers'
import {
  abandonSsoCallback,
  beginSsoLogin,
  completeSsoLogin,
  hasSsoCallback,
  isHostingServer,
  pendingSsoBoltHost,
  takeSsoAutoRedirect
} from 'shared/services/sso/pkceFlow'
import {
  APP_START,
  CLOUD_SCHEMES,
  USER_CLEAR,
  getAllowedBoltSchemes,
  getHostedUrl,
  hasDiscoveryEndpoint,
  hostingServerDiscovered,
  inDesktop
} from 'shared/modules/app/appDuck'
import {
  getConnection,
  updateConnection
} from 'shared/modules/connections/connectionsDuck'
import { NEO4J_CLOUD_DOMAINS } from 'shared/modules/settings/settingsDuck'
import { AUTH_STORAGE_CONNECT_HOST, isCloudHost } from 'shared/services/utils'

export const NAME = 'discover-bolt-host'
export const CONNECTION_ID = '$$discovery'

const initialState = {}
// Actions
const SET = `${NAME}/SET`
export const DONE = `${NAME}/DONE`
export const INJECTED_DISCOVERY = `${NAME}/INJECTED_DISCOVERY`

export const NO_SSO_PROVIDERS_ERROR_TEXT = 'No SSO providers found'

// Reducer
export default function reducer(state = initialState, action: any = {}) {
  switch (action.type) {
    case APP_START:
      return { ...initialState, ...state }
    case SET:
      return {
        ...state,
        boltHost: action.boltHost
      }
    default:
      return state
  }
}

// Action Creators
export const setBoltHost = (bolt: any) => {
  return {
    type: SET,
    boltHost: bolt
  }
}

export const updateDiscoveryConnection = (props: any) => {
  return updateConnection({
    ...props,
    id: CONNECTION_ID,
    name: CONNECTION_ID,
    type: 'bolt'
  })
}

export const getBoltHost = (state: any) => {
  return state.discovery.boltHost
}

const getAllowedBoltSchemesForHost = (
  state: any,
  host: string,
  encryptionFlag?: any
) =>
  isCloudHost(host, NEO4J_CLOUD_DOMAINS)
    ? CLOUD_SCHEMES
    : getAllowedBoltSchemes(state, encryptionFlag)

const updateDiscoveryState = (action: any, store: any) => {
  const keysToCopy = [
    'username',
    'password',
    'requestedUseDb',
    'restApi',
    'supportsMultiDb'
  ]
  const updateObj: any = keysToCopy.reduce(
    (accObj, key) => (action[key] ? { ...accObj, [key]: action[key] } : accObj),
    { host: action.forceUrl }
  )

  if (typeof action.encrypted !== 'undefined') {
    updateObj.encrypted = action.encrypted
  }

  const updateAction = updateDiscoveryConnection(updateObj)
  store.dispatch(updateAction)
}

export const injectDiscoveryEpic = (action$: any, store: any) =>
  action$
    .ofType(INJECTED_DISCOVERY)
    .map((action: any) => {
      const connectUrl = generateBoltUrl(
        getAllowedBoltSchemesForHost(
          store.getState(),
          action.host,
          action.encrypted
        ),
        action.host
      )
      return updateDiscoveryState({ ...action, forceUrl: connectUrl }, store)
    })
    .mapTo({ type: DONE })

export const discoveryOnStartupEpic = (some$: any, store: any) => {
  return some$
    .ofType(APP_START)
    .map((action: any) => {
      if (!action.url) return action
      const { searchParams } = new URL(action.url)

      const passedUrl =
        searchParams.get('dbms') || searchParams.get('connectURL')

      const passedDb = searchParams.get('db')

      if (passedUrl) {
        action.forceUrl = decodeURIComponent(passedUrl)
        action.requestedUseDb = passedDb
      }

      const discoveryUrl = searchParams.get('discoveryURL')

      if (discoveryUrl) {
        action.discoveryUrl = discoveryUrl
      }

      // A sign-in callback is completed against the Bolt host its transaction was started for.
      const sessionStorageHost =
        (hasSsoCallback() && pendingSsoBoltHost()) ||
        sessionStorage.getItem(AUTH_STORAGE_CONNECT_HOST)
      sessionStorage.removeItem(AUTH_STORAGE_CONNECT_HOST)
      if (sessionStorageHost) {
        action.sessionStorageHost = sessionStorageHost
      }

      const discoveryConnection = getConnection(store.getState(), CONNECTION_ID)
      if (discoveryConnection) {
        action.discoveryConnection = discoveryConnection
      }

      return action
    })
    .merge(some$.ofType(USER_CLEAR))
    .mergeMap(async (action: any) => {
      if (inDesktop(store.getState())) {
        return { type: 'NOOP' }
      }
      const merged = await getAndMergeDiscoveryData({
        action,
        hostedUrl: getHostedUrl(store.getState()) ?? window.location.href,
        hasDiscoveryEndpoint: hasDiscoveryEndpoint(store.getState()),
        generateBoltUrlWithAllowedScheme: (boltUrl: string) =>
          generateBoltUrl(
            getAllowedBoltSchemesForHost(store.getState(), boltUrl),
            boltUrl
          )
      })

      const hostingBoltServer = merged?.hostingServer?.host ?? null
      store.dispatch(hostingServerDiscovered(hostingBoltServer))
      const servedThisBrowser = (boltHost: unknown) =>
        isHostingServer(hostingBoltServer, boltHost)
      if (!merged) {
        if (hasSsoCallback()) {
          abandonSsoCallback()
          authLog('Single sign-on callback dropped: no server discovery')
        }
        return {
          type: DONE,
          discovered: {
            SSOProviders: [],
            SSOError: NO_SSO_PROVIDERS_ERROR_TEXT
          }
        }
      }
      const { hostingServer, providerLists, ...discoveryData } = merged
      if (action.discoveryUrl) discoveryData.hasDiscoveryUrl = true
      // The serving server is the authority on its own providers.
      if (
        hostingServer &&
        discoveryData.host &&
        servedThisBrowser(discoveryData.host)
      ) {
        Object.assign(
          discoveryData,
          hostingProvidersFor(discoveryData.host, hostingServer)
        )
      }
      const SSOProviders = discoveryData.SSOProviders || []

      let SSOError =
        SSOProviders.length > 0 ? undefined : NO_SSO_PROVIDERS_ERROR_TEXT
      const SSORedirectId = takeSsoAutoRedirect()
      if (SSORedirectId) {
        authLog(`Initialized with idpId: "${SSORedirectId}"`)

        const target = discoveryData.host || ''
        // An automatic sign-in uses only what the hosting server's own discovery advertises: its provider and its
        // Bolt server. A server or provider named by a link, a discovery URL or a saved connection could be
        // anyone's, so its sign-in is started only by the user, on the form that shows the server's address.
        const hostingProvider =
          hostingServer && servedThisBrowser(target)
            ? providersFor(hostingServer.host, hostingServer).find(
                ({ id }) => id === SSORedirectId
              )
            : undefined
        const offered = [
          ...SSOProviders,
          ...providersFor(hostingServer?.host, hostingServer)
        ].some(({ id }) => id === SSORedirectId)
        if (hostingServer && hostingProvider) {
          try {
            await beginSsoLogin(hostingProvider, hostingServer.host)
          } catch (e) {
            if (e instanceof Error) {
              SSOError = e.message
              authLog(e.message)
            }
          }
        } else if (offered) {
          discoveryData.authenticationMethod = SSO
          SSOError = servedThisBrowser(target)
            ? 'Single sign-on was not started automatically because the server that served this Browser does not offer the requested provider. Choose a provider to sign in.'
            : `Single sign-on to ${target} was not started automatically because that server did not serve this Browser. Check the connect URL, then choose the provider to sign in.`
          authLog(
            'Automatic single sign-on refused: the server or provider did not come from the serving server'
          )
        } else {
          authLog(
            `No SSO provider with id: "${SSORedirectId}" found in discovery data`
          )
        }
      } else if (hasSsoCallback()) {
        authLog('Completing the single sign-on callback')

        try {
          // Checked against the providers of the server the sign-in was started for, from its own discovery,
          // merged as for the connect form: lists from the server's own address first on a provider id collision.
          const { username, boltHost } = await completeSsoLogin(
            startedFor =>
              mergedProviders(startedFor, providerLists).SSOProviders ?? []
          )

          return {
            type: DONE,
            discovered: {
              ...discoveryData,
              // Connect to the server the sign-in was started for, not to an address its discovery names.
              host: boltHost,
              SSOError: undefined,
              username,
              password: '',
              authenticationMethod: SSO,
              attemptSSOLogin: true
            }
          }
        } catch (e) {
          // The form opens on single sign-on so that the refusal is shown.
          discoveryData.authenticationMethod = SSO
          SSOError = e instanceof Error ? e.message : 'Single sign-on failed.'
          authLog(SSOError)
        }
      }

      // A callback is completed or refused above; none may wait for a later page start.
      if (hasSsoCallback()) abandonSsoCallback()
      if (SSOError) {
        discoveryData.SSOError = SSOError
      }
      return { type: DONE, discovered: { ...discoveryData } }
    })
    .map((a: any) => a)
}
