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
import { pick } from 'lodash'
import { authLog } from 'neo4j-client-sso'

import { getDiscoveryEndpoint } from 'services/bolt/boltHelpers'
import { boltToHttp, boltUrlsHaveSameHost } from 'services/boltscheme.utils'
import {
  Connection,
  DiscoverableData
} from 'shared/modules/connections/connectionsDuck'
import { NEO4J_CLOUD_DOMAINS } from 'shared/modules/settings/settingsDuck'
import { parseURLWithDefaultProtocol, isCloudHost } from 'shared/services/utils'
import {
  DiscoveryResult,
  FetchError,
  fetchDiscoveryDataFromUrl
} from 'shared/services/sso/ssoDiscovery'
import {
  HostingDiscovery,
  ProviderList,
  hostingProviders,
  isDiscoveryDocumentUrl,
  mergedProviders,
  vouchedProviders
} from 'shared/services/sso/providerOrigin'

type ExtraDiscoveryFields = {
  host?: string
  neo4jVersion?: string
  neo4jEdition?: string
}

type BrowserDiscoveryResult = DiscoveryResult & ExtraDiscoveryFields

export async function fetchBrowserDiscoveryDataFromUrl(
  url: string
): Promise<BrowserDiscoveryResult> {
  const res = await fetchDiscoveryDataFromUrl(url)
  const { otherDataDiscovered } = res

  if (res.status === FetchError) {
    return res
  }

  const strOrUndefined = (val: unknown) =>
    typeof val === 'string' ? val : undefined

  const host = strOrUndefined(
    otherDataDiscovered.bolt_routing ||
      otherDataDiscovered.bolt_direct ||
      otherDataDiscovered.bolt
  )
  const neo4jVersion = strOrUndefined(otherDataDiscovered.neo4j_version)
  const neo4jEdition = strOrUndefined(otherDataDiscovered.neo4j_edition)

  return {
    ...res,
    host,
    ...(host ? { host } : {}),
    ...(neo4jEdition ? { neo4jEdition } : {}),
    ...(neo4jVersion ? { neo4jVersion } : {})
  }
}

type DataFromPreviousAction = {
  forceUrl: string
  discoveryUrl: string
  sessionStorageHost: string | null
  requestedUseDb?: string
  encrypted?: boolean
  restApi?: string
  discoveryConnection?: Connection
}

export type MergedDiscoveryData = DiscoverableData & {
  // What the hosting server's own discovery endpoint (the server that served this Browser) advertises: the only
  // source trusted to start a sign-in without the user's choice.
  hostingServer?: HostingDiscovery
  // Every provider list accepted from this discovery, each for its own server (a sign-in callback is checked
  // against the list of the server it was started for).
  providerLists: ProviderList[]
}

type GetAndMergeDiscoveryDataParams = {
  action: DataFromPreviousAction
  hostedUrl: string
  hasDiscoveryEndpoint: boolean
  generateBoltUrlWithAllowedScheme: (boltUrl: string) => string
}
type TaggedDiscoveryData = DiscoverableData & {
  source: DiscoveryDataSource
  urlMissing: boolean
  host: string
  onlyCheckForHost: boolean
  // The URL Browser fetched this discovery from, if any, and the Bolt server it asked (its own address).
  fetchedFrom: string | undefined
  askedFor?: string
}

type DiscoveryDataSource =
  | 'connectForm'
  | 'discoveryUrl'
  | 'connectUrl'
  | 'discoveryConnection'
  | 'discoveryEndpoint'
export const CONNECT_FORM = 'connectForm'
export const DISCOVERY_URL = 'discoveryURL'
export const CONNECT_URL = 'connectURL'
export const DISCOVERY_CONNECTION = 'discoveryConnection'
export const DISCOVERY_ENDPOINT = 'discoveryEndpoint'

const onlyTruthyValues = (obj: any) =>
  Object.entries(obj)
    .filter(item => item[1] /* truthy check on value */)
    .reduce((acc, [key, value]) => ({ ...acc, [key]: value }), {})

export async function getAndMergeDiscoveryData({
  action,
  hostedUrl,
  hasDiscoveryEndpoint,
  generateBoltUrlWithAllowedScheme
}: GetAndMergeDiscoveryDataParams): Promise<MergedDiscoveryData | null> {
  const { sessionStorageHost, forceUrl, discoveryConnection } = action

  let dataFromForceUrl: DiscoverableData = {}
  let dataFromConnection: DiscoverableData = {}

  const forceUrlData = forceUrl ? parseURLWithDefaultProtocol(forceUrl) : null
  if (forceUrlData) {
    const { username, protocol, host } = forceUrlData

    const discovered = {
      username,
      requestedUseDb: action.requestedUseDb,
      host: `${protocol ? `${protocol}//` : ''}${host}`,
      supportsMultiDb: !!action.requestedUseDb,
      encrypted: action.encrypted,
      restApi: action.restApi,
      hasForceUrl: true
    }

    dataFromForceUrl = onlyTruthyValues(discovered)
  } else if (discoveryConnection) {
    const discovered = {
      username: discoveryConnection.username,
      requestedUseDb: discoveryConnection.db,
      host: discoveryConnection.host,
      supportsMultiDb: !!discoveryConnection.db
    }

    dataFromConnection = onlyTruthyValues(discovered)
  }

  // A Bolt server answers discovery on its own address.
  const ownDiscoveryUrl = (boltHost: string | undefined) =>
    boltHost
      ? boltToHttp(generateBoltUrlWithAllowedScheme(boltHost))
      : undefined
  const sessionStorageHostUrl = ownDiscoveryUrl(sessionStorageHost || undefined)
  const forceUrlHostUrl = ownDiscoveryUrl(dataFromForceUrl.host)
  const discoveryConnectionHostUrl = ownDiscoveryUrl(dataFromConnection.host)
  const discoveryEndpointUrl = hasDiscoveryEndpoint
    ? getDiscoveryEndpoint(hostedUrl)
    : undefined
  const fetchOrNull = (url: string | undefined) =>
    url ? fetchBrowserDiscoveryDataFromUrl(url) : Promise.resolve(null)

  const sessionStorageHostPromise = fetchOrNull(sessionStorageHostUrl)
  const forceUrlHostPromise = fetchOrNull(forceUrlHostUrl)
  const discoveryConnectionHostPromise = fetchOrNull(discoveryConnectionHostUrl)
  // A link's discovery URL is read only when it can be a server's discovery document (the root, no query).
  const discoveryUrl = isDiscoveryDocumentUrl(action.discoveryUrl)
    ? action.discoveryUrl
    : undefined
  if (action.discoveryUrl && !discoveryUrl)
    authLog(
      'Ignoring the discoveryURL: a server answers discovery at its root, without a path or query.'
    )
  const discoveryUrlParamPromise = fetchOrNull(discoveryUrl)
  const discoveryEndpointPromise = fetchOrNull(discoveryEndpointUrl)

  // Promise all is safe since fetchDataFromDiscoveryUrl never rejects
  const [
    sessionStorageHostData,
    forceUrlHostData,
    discoveryUrlParamData,
    discoveryConnectionHostData,
    discoveryEndpointData
  ] = await Promise.all([
    sessionStorageHostPromise,
    forceUrlHostPromise,
    discoveryUrlParamPromise,
    discoveryConnectionHostPromise,
    discoveryEndpointPromise
  ])

  // Ordered by importance, top-most data takes precedence
  const foundDiscoveryData: TaggedDiscoveryData[] = [
    {
      source: CONNECT_FORM,
      urlMissing: sessionStorageHostData === null,
      ...sessionStorageHostData,
      fetchedFrom: sessionStorageHostUrl,
      askedFor: sessionStorageHost || undefined,
      host: sessionStorageHostData?.host || sessionStorageHost
    },
    {
      source: CONNECT_URL,
      // The "dataFromForceURL" we want to keep regardless if there was a network request or not.
      // if we're dealing with a pre 4.4 server the disc request will fail even as there's a db present
      onlyCheckForHost: true,
      urlMissing: forceUrlHostData === null,
      ...dataFromForceUrl,
      ...forceUrlHostData,
      fetchedFrom: forceUrlHostUrl,
      askedFor: dataFromForceUrl.host,
      host: forceUrlHostData?.host || dataFromForceUrl.host
    },
    {
      source: DISCOVERY_URL,
      urlMissing: discoveryUrlParamData === null,
      ...discoveryUrlParamData,
      fetchedFrom: discoveryUrl
    },
    {
      source: DISCOVERY_CONNECTION,
      urlMissing: discoveryConnectionHostData === null,
      ...discoveryConnectionHostData,
      fetchedFrom: discoveryConnectionHostUrl,
      askedFor: dataFromConnection.host,
      host: discoveryConnectionHostData?.host || discoveryConnection?.host
    },
    {
      source: DISCOVERY_ENDPOINT,
      urlMissing: discoveryEndpointData === null,
      ...discoveryEndpointData,
      fetchedFrom: discoveryEndpointUrl
    }
  ].filter((entry): entry is TaggedDiscoveryData => {
    if ('onlyCheckForHost' in entry && !entry.onlyCheckForHost) {
      if (entry.urlMissing || !('status' in entry)) {
        authLog(`Found no url from source: ${entry.source} to fetch.`)
        return false
      }

      if (entry.status === FetchError) {
        authLog(`Failed to fetch source: ${entry.source}.`)
        return false
      }
    }

    if (!('host' in entry) || !entry.host) {
      authLog(
        `Couldn't find bolt host to associate with discovery data from source ${entry.source}, dropping.`
      )
      return false
    }
    return true
  })

  // Each source's providers enter here, for the server the source names, or not at all: only the serving server's
  // own discovery endpoint, or discovery served by the named server's own host, speaks for that server. A server
  // Browser asked on its own address also keeps its list for that address when its discovery names another.
  const providerLists: ProviderList[] = []
  const normalisedDiscoveryData: TaggedDiscoveryData[] = foundDiscoveryData.map(
    entry => {
      const target = generateBoltUrlWithAllowedScheme(entry.host)
      // The Bolt URL whose discovery address Browser derived itself for this source (fetchedFrom), if any.
      const askedFor = entry.askedFor
        ? generateBoltUrlWithAllowedScheme(entry.askedFor)
        : undefined
      const { SSOProviders, SSOProvidersFor, ownAddress } =
        entry.source === DISCOVERY_ENDPOINT
          ? hostingProviders(target, entry.SSOProviders)
          : vouchedProviders(
              entry.fetchedFrom,
              target,
              entry.SSOProviders,
              askedFor
            )
      const own: ProviderList = { SSOProviders, SSOProvidersFor, ownAddress }
      const asked =
        askedFor && askedFor !== target
          ? vouchedProviders(
              entry.fetchedFrom,
              askedFor,
              entry.SSOProviders,
              askedFor
            )
          : {}
      for (const list of [own, asked])
        if (list.SSOProviders?.length) providerLists.push(list)
      if (entry.SSOProviders?.length && !own.SSOProviders?.length)
        authLog(
          `Dropping SSO providers from ${entry.source} for ${target}: not served by that server.`
        )
      return { ...entry, ...own }
    }
  )

  if (normalisedDiscoveryData.length === 0) {
    authLog('No valid discovery data found, aborting SSO flow')
    return null
  }

  const [mainDiscoveryData, ...otherDiscoveryData] = normalisedDiscoveryData
  authLog(
    `Using host: ${mainDiscoveryData.host} from ${mainDiscoveryData.source} for SSO flow.`
  )

  const keysToCopy: (keyof DiscoverableData)[] = [
    'username',
    'password',
    'requestedUseDb',
    'restApi',
    'supportsMultiDb',
    'host',
    'encrypted',
    'SSOError',
    'neo4jVersion',
    'hasForceUrl'
  ]

  const target = generateBoltUrlWithAllowedScheme(mainDiscoveryData.host)
  let mergedDiscoveryData: DiscoverableData & { host: string } = pick(
    mainDiscoveryData,
    keysToCopy
  ) as DiscoverableData & { host: string }
  const mergedLists: ProviderList[] = [mainDiscoveryData]
  if (otherDiscoveryData.length > 0) {
    const otherDiscoveryDataWithMatchingHost = otherDiscoveryData.filter(
      ({ host, source }) => {
        if (boltUrlsHaveSameHost(mainDiscoveryData.host, host)) {
          return true
        } else {
          authLog(
            `Dropping discovery data from ${source} as it's bolt host: ${host} doesn't match ${mainDiscoveryData.host}.`
          )
          return false
        }
      }
    )

    otherDiscoveryDataWithMatchingHost.forEach(data => {
      authLog(`Merging discovery data from ${data.source} as hosts match`)
      mergedLists.push(data)
      mergedDiscoveryData = {
        ...pick(data, keysToCopy),
        ...mergedDiscoveryData
      }
    })
  }

  const isAura = isCloudHost(mergedDiscoveryData.host, NEO4J_CLOUD_DOMAINS)
  mergedDiscoveryData.supportsMultiDb =
    !!action.requestedUseDb ||
    (!isAura &&
      parseInt((mergedDiscoveryData.neo4jVersion || '0').charAt(0)) >= 4)

  mergedDiscoveryData.host = target
  // Only lists accepted for this same server are merged; on an id collision the server's own address wins.
  const { SSOProviders, SSOProvidersFor } = mergedProviders(target, mergedLists)
  mergedDiscoveryData.SSOProviders = SSOProviders
  mergedDiscoveryData.SSOProvidersFor = SSOProvidersFor

  const hostingHost =
    discoveryEndpointData &&
    discoveryEndpointData.status !== FetchError &&
    discoveryEndpointData.host
      ? generateBoltUrlWithAllowedScheme(discoveryEndpointData.host)
      : undefined
  const hostingServer = hostingHost
    ? hostingProviders(hostingHost, discoveryEndpointData?.SSOProviders)
    : undefined

  return hostingServer
    ? { ...mergedDiscoveryData, hostingServer, providerLists }
    : { ...mergedDiscoveryData, providerLists }
}
