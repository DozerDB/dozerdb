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
import 'isomorphic-fetch'
import nock from 'nock'

import { getAndMergeDiscoveryData } from './discoveryHelpers'
import { fakeDiscoveryResponse } from './discoveryMocks'

const baseAction = {
  encrypted: false,
  requestedUseDb: '',
  restApi: '',
  sessionStorageHost: '',
  forceUrl: '',
  discoveryUrl: ''
}
const sessionStorageHost = 'http://sessionStorageHost.com'
const hostedUrl = 'http://hostedURL.com'
const forceUrl = 'http://forceURL.com'
const discoveryUrl = 'http://discoveryURL.com'
const generateBoltUrlWithAllowedScheme = (s: string) => s

let logs = []
const logger = console.log
describe('getAndMergeDiscoveryData', () => {
  beforeAll(() => {
    console.log = (text: string) => logs.push(text)
  })

  beforeEach(() => {
    logs = []
  })
  beforeAll(() => {
    nock.disableNetConnect()
    if (!nock.isActive()) {
      nock.activate()
    }
  })

  afterEach(() => {
    nock.cleanAll()
  })

  afterAll(() => {
    console.log = logger
    nock.restore()
  })

  test('finds host when only discovery endpoint (with SSO) is set up', async () => {
    const boltHost = 'neo4j://localhost:7687'
    const browserHost = 'http://localhost:7474'
    const neo4jVersion = '4.4.1'

    nock(browserHost)
      .get('/')
      .reply(200, fakeDiscoveryResponse({ host: boltHost, neo4jVersion }))

    // When
    const discoveryData = await getAndMergeDiscoveryData({
      action: baseAction,
      hostedUrl: browserHost,
      generateBoltUrlWithAllowedScheme,
      hasDiscoveryEndpoint: true
    })
    expect(discoveryData).toBeTruthy()
    expect(discoveryData?.host).toEqual(boltHost)
    //expect(discoveryData?.source).toEqual(DISCOVERY_ENDPOINT)
    expect(discoveryData?.SSOProviders).toEqual([])
    expect(discoveryData?.SSOError).toEqual(undefined)
    expect(discoveryData?.neo4jVersion).toEqual(neo4jVersion)
  })

  test('keeps DozerDB providers that rely on the issuer discovery document or need migration', async () => {
    const boltHost = 'neo4j+s://db.test:7687'
    const browserHost = 'https://db.test:7473'
    const discovered = {
      id: 'oidc-fixture',
      name: 'Fixture SSO',
      auth_flow: 'pkce',
      issuer: 'https://idp.test/realms/dozer',
      well_known_discovery_uri:
        'https://idp.test/realms/dozer/.well-known/openid-configuration',
      params: {
        client_id: 'dozer-browser',
        response_type: 'code',
        scope: 'openid'
      },
      config: { code_challenge_method: 'S256' },
      visible: true
    }
    const legacy = {
      id: 'oidc-legacy',
      name: 'Legacy',
      auth_flow: 'implicit',
      auth_endpoint: 'https://idp.test/auth',
      params: { client_id: 'old', response_type: 'token', scope: 'openid' }
    }
    nock(browserHost)
      .get('/')
      .reply(200, {
        bolt_routing: boltHost,
        bolt_direct: boltHost,
        neo4j_version: '2026.10.2',
        neo4j_edition: 'enterprise',
        auth_config: {
          oidc_providers: [discovered, legacy, { id: 'malformed' }]
        }
      })
    const discoveryData = await getAndMergeDiscoveryData({
      action: baseAction,
      hostedUrl: browserHost,
      generateBoltUrlWithAllowedScheme,
      hasDiscoveryEndpoint: true
    })
    expect(discoveryData?.SSOProviders).toEqual([
      discovered,
      { ...legacy, visible: true }
    ])
  })

  test('finds host when only discovery endpoint (pre 4.4, without SSO) is set up', async () => {
    const boltHost = 'neo4j://localhost:7687'
    const browserHost = 'http://localhost:7474'
    const neo4jVersion = '4.3.1'

    nock(browserHost).get('/').reply(200, {
      bolt_routing: boltHost,
      bolt_direct: boltHost,
      neo4j_version: neo4jVersion,
      neo4j_edition: 'enterprise'
    })

    // When
    const discoveryData = await getAndMergeDiscoveryData({
      action: baseAction,
      hostedUrl: browserHost,
      generateBoltUrlWithAllowedScheme,
      hasDiscoveryEndpoint: true
    })
    expect(discoveryData).toBeTruthy()
    expect(discoveryData?.host).toEqual(boltHost)

    expect(discoveryData?.SSOProviders).toEqual([])
    expect(discoveryData?.SSOError).toEqual(undefined)
    expect(discoveryData?.neo4jVersion).toEqual(neo4jVersion)
  })

  test('finds and priotises sso providers from session storage/connect form when all discovery sources are present, but doesnt merge when hosts differ', async () => {
    // Given
    ;[hostedUrl, forceUrl, discoveryUrl].forEach(host =>
      nock(host)
        .get('/')
        .reply(
          200,
          fakeDiscoveryResponse({ providerIds: ['azure'], host: 'otherhost' })
        )
    )

    // DozerDB: the connect form's server answers discovery on its own host.
    nock(sessionStorageHost)
      .get('/')
      .reply(
        200,
        fakeDiscoveryResponse({
          providerIds: ['google', 'lundskommun'],
          host: 'bolt://sessionStorageHost.com:7687'
        })
      )

    const action = {
      ...baseAction,
      discoveryUrl: discoveryUrl,
      forceUrl: forceUrl,
      sessionStorageHost
    }

    // When
    const discoveryData = await getAndMergeDiscoveryData({
      action,
      hostedUrl: hostedUrl,
      generateBoltUrlWithAllowedScheme,
      hasDiscoveryEndpoint: true
    })

    // Then
    expect(discoveryData).toBeTruthy()
    expect(discoveryData?.SSOProviders?.map(p => p.id)).toEqual([
      'google',
      'lundskommun'
    ])
    // expect(discoveryData?.source).toEqual(CONNECT_FORM)
  })

  test('finds sso providers from all discovery sources but keeps only those served by the named server', async () => {
    // DozerDB: every source names the same Bolt server, but only the serving server's own discovery endpoint
    // speaks for it; discovery fetched from other hosts may name a target, never its providers.
    const hasDiscoveryEndpoint = true
    ;[
      { host: sessionStorageHost, providerIds: ['malmöstad'] },
      { host: hostedUrl, providerIds: ['trelleborg'] },
      { host: forceUrl, providerIds: ['göteborg'] },
      { host: discoveryUrl, providerIds: ['petalburg'] }
    ].forEach(({ host, providerIds }) => {
      nock(host)
        .get('/')
        .reply(200, fakeDiscoveryResponse({ providerIds, host: 'bolthost' }))
    })

    const action = {
      ...baseAction,
      discoveryUrl: discoveryUrl,
      forceUrl: forceUrl,
      sessionStorageHost
    }

    // When
    const discoveryData = await getAndMergeDiscoveryData({
      action,
      hostedUrl: hostedUrl,
      generateBoltUrlWithAllowedScheme,
      hasDiscoveryEndpoint
    })

    // Then
    expect(discoveryData).toBeTruthy()
    expect(discoveryData?.host).toEqual('bolthost')
    expect(discoveryData?.SSOProviders?.map(p => p.id)).toEqual(['trelleborg'])
  })

  test('finds sso providers from some providers and merges without overriding', async () => {
    // DozerDB: each source is served by the named server's own host (on different ports), so all are merged.
    const own = (port: number) => `http://bolthost:${port}`
    const hasDiscoveryEndpoint = true
    ;[
      { host: own(7001), providerIds: ['malmöstad'] },
      { host: own(7002), providerIds: ['trelleborg'] },
      { host: own(7003), providerIds: ['göteborg'] },
      { host: own(7004), providerIds: ['petalburg'] }
    ].forEach(({ host, providerIds }) => {
      nock(host)
        .get('/')
        .reply(
          200,
          fakeDiscoveryResponse({ providerIds, host: 'bolt://bolthost:7687' })
        )
    })

    const action = {
      ...baseAction,
      discoveryUrl: own(7004),
      forceUrl: 'bolt://bolthost:7003',
      sessionStorageHost: 'bolt://bolthost:7001'
    }

    // When
    const discoveryData = await getAndMergeDiscoveryData({
      action,
      hostedUrl: own(7002),
      generateBoltUrlWithAllowedScheme,
      hasDiscoveryEndpoint
    })

    // Then
    expect(discoveryData).toBeTruthy()
    expect(discoveryData?.host).toEqual('bolt://bolthost:7687')
    expect(discoveryData?.SSOProviders?.map(p => p.id)).toEqual([
      'malmöstad',
      'göteborg',
      'petalburg',
      'trelleborg'
    ])
    //expect(discoveryData?.source).toEqual(CONNECT_FORM)
  })

  test("a discovery URL that claims another server and reuses its provider id never replaces that server's own provider", async () => {
    const B = 'neo4j://b.test:7687'
    const provider = (id: string, issuer: string) => ({
      ...fakeDiscoveryResponse({ providerIds: [id] }).auth_config
        .oidc_providers[0],
      issuer
    })
    nock('http://evil.test:7474')
      .get('/')
      .reply(200, {
        bolt_routing: B,
        auth_config: {
          oidc_providers: [
            provider('oidc-b', 'https://idp.evil.test'),
            provider('oidc-extra', 'https://idp.evil.test')
          ]
        }
      })
    nock('http://b.test:7687')
      .get('/')
      .reply(200, {
        bolt_routing: B,
        auth_config: {
          oidc_providers: [provider('oidc-b', 'https://idp.b.test')]
        }
      })
    const discoveryData = await getAndMergeDiscoveryData({
      action: {
        ...baseAction,
        discoveryUrl: 'http://evil.test:7474/',
        discoveryConnection: { host: B } as any
      },
      hostedUrl,
      generateBoltUrlWithAllowedScheme,
      hasDiscoveryEndpoint: false
    })
    expect(discoveryData?.host).toBe(B)
    expect(
      discoveryData?.SSOProviders?.map(({ id, issuer }) => [id, issuer])
    ).toEqual([['oidc-b', 'https://idp.b.test']])
    expect(discoveryData?.SSOProvidersFor).toBe(B)
  })
})

// Tests yet not written:
// test connect form and connectURL working even when host is missing
// new check
// Correct sso error
// test with weird stuff in localstorage
// check the data that comes form forcde uRL
