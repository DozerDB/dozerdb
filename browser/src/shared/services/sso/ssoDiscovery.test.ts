/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
import 'isomorphic-fetch'
import nock from 'nock'

import { FetchError, Success, fetchDiscoveryDataFromUrl } from './ssoDiscovery'
import { vouchedProviders } from './providerOrigin'
import { getAndMergeDiscoveryData } from 'shared/modules/discovery/discoveryHelpers'
import { SSOProvider } from 'shared/modules/connections/connectionsDuck'

// The discovery document, not the host name, defines a server's single sign-on providers: Browser reads
// providers only from the document a server answers at its root, never through a redirect and never from
// another path or a query on the same host (an upload, a page or a redirect there is not the server's own).
const SERVER = 'https://db.test:7473'
const BOLT = 'neo4j+s://db.test:7687'

const provider = (issuer: string): SSOProvider => ({
  id: 'oidc-fixture',
  name: 'Fixture SSO',
  auth_flow: 'pkce',
  issuer,
  auth_endpoint: `${issuer}/auth`,
  token_endpoint: `${issuer}/token`,
  params: { client_id: 'browser', response_type: 'code', scope: 'openid' },
  visible: true
})

const discovery = (issuer: string) => ({
  bolt_routing: BOLT,
  auth_config: { oidc_providers: [provider(issuer)] }
})

beforeAll(() => {
  nock.disableNetConnect()
  if (!nock.isActive()) nock.activate()
  jest.spyOn(console, 'log').mockImplementation(() => undefined)
})

afterEach(() => {
  nock.cleanAll()
})

describe('the discovery document defines the provider origin', () => {
  test('a discovery answer that redirects is refused, wherever it points', async () => {
    nock(SERVER)
      .get('/')
      .reply(302, '', { Location: `${SERVER}/elsewhere/` })
    const target = nock(SERVER)
      .get('/elsewhere/')
      .reply(200, discovery('https://idp.evil.test'))
    const result = await fetchDiscoveryDataFromUrl(`${SERVER}/`)
    expect(result.status).toBe(FetchError)
    expect(result.SSOProviders).toEqual([])
    expect(target.isDone()).toBe(false)
  })

  test('a discovery answer that redirects to another host is refused', async () => {
    nock(SERVER).get('/').reply(307, '', { Location: 'https://evil.test/' })
    const target = nock('https://evil.test')
      .get('/')
      .reply(200, discovery('https://idp.evil.test'))
    const result = await fetchDiscoveryDataFromUrl(`${SERVER}/`)
    expect(result.status).toBe(FetchError)
    expect(target.isDone()).toBe(false)
  })

  test('a discovery document at the root is read as before', async () => {
    nock(SERVER).get('/').reply(200, discovery('https://idp.db.test'))
    const result = await fetchDiscoveryDataFromUrl(`${SERVER}/`)
    expect(result.status).toBe(Success)
    expect(result.SSOProviders.map(p => p.issuer)).toEqual([
      'https://idp.db.test'
    ])
  })

  test.each([
    ['another path on the same host', `${SERVER}/uploads/discovery.json`],
    ['the root with a query', `${SERVER}/?format=json`],
    ['a path written with dot segments', `${SERVER}/a/..`],
    ['an encoded dot segment', `${SERVER}/%2e%2e/`],
    ['an encoded slash after a dot segment', `${SERVER}/a/..%2F`],
    ['user information in the address', 'https://user@db.test:7473/'],
    ['a fragment', `${SERVER}/#discovery`]
  ])('providers from %s are not the server’s', (_case, fetchedFrom) => {
    expect(
      vouchedProviders(fetchedFrom, BOLT, [provider('https://idp.evil.test')])
        .SSOProviders
    ).toEqual([])
  })

  test.each([
    ['the root on another port of the same host', 'https://db.test:9443/'],
    ['the root without a trailing slash', 'https://db.test:7473'],
    ['the root on the Bolt port', 'https://db.test:7687/']
  ])('providers from %s are the server’s', (_case, fetchedFrom) => {
    const list = vouchedProviders(fetchedFrom, BOLT, [
      provider('https://idp.db.test')
    ])
    expect(list.SSOProviders?.length).toBe(1)
    expect(list.SSOProvidersFor).toBe(BOLT)
  })

  test('on a provider id collision, the server’s own address beats a root document on another port', async () => {
    // A remembered server (its own discovery on its Bolt address) and a link's discoveryURL at the root of another
    // port on the same host, listing the same provider id with other endpoints.
    nock('https://db.test:9443')
      .get('/')
      .reply(200, discovery('https://idp.other-port.test'))
    nock('https://db.test:7687')
      .get('/')
      .reply(200, discovery('https://idp.db.test'))
    const merged = await getAndMergeDiscoveryData({
      action: {
        encrypted: false,
        requestedUseDb: '',
        restApi: '',
        sessionStorageHost: '',
        forceUrl: '',
        discoveryUrl: 'https://db.test:9443/',
        discoveryConnection: { host: BOLT } as any
      } as any,
      hostedUrl: 'https://browser.test/browser/',
      hasDiscoveryEndpoint: false,
      generateBoltUrlWithAllowedScheme: (s: string) => s
    })
    expect(merged?.host).toBe(BOLT)
    expect(merged?.SSOProviders?.map(p => p.issuer)).toEqual([
      'https://idp.db.test'
    ])
  })

  test('only the address Browser derived for the named server, or the Bolt port, makes a list the server’s own', () => {
    const providers = [provider('https://idp.db.test')]
    const portless = 'neo4j+s://db.test'
    expect(
      vouchedProviders('https://db.test', BOLT, providers, portless).ownAddress
    ).toBe(true)
    // The same document without a named server (a link's discoveryURL) is the server's, but not its own address.
    expect(
      vouchedProviders('https://db.test', BOLT, providers).ownAddress
    ).toBeUndefined()
    // A named server with an explicit port is asked on that port only.
    expect(
      vouchedProviders('https://db.test:9443/', BOLT, providers, BOLT)
        .ownAddress
    ).toBeUndefined()
    // Plain http for an encrypted server never counts.
    expect(
      vouchedProviders('http://db.test', BOLT, providers, portless).SSOProviders
    ).toEqual([])
  })

  test('on a provider id collision, a remembered server written without a port keeps its own list first', async () => {
    // The server was remembered without a port: Browser derives its discovery address (https://db.test, port 443)
    // itself, while the document names the Bolt port 7687. The list Browser fetched from the address it derived
    // for that server still beats a link's discoveryURL on another port of the same host.
    nock('https://db.test:9443')
      .get('/')
      .reply(200, discovery('https://idp.other-port.test'))
    const own = nock('https://db.test')
      .get('/')
      .reply(200, discovery('https://idp.db.test'))
    const merged = await getAndMergeDiscoveryData({
      action: {
        encrypted: false,
        requestedUseDb: '',
        restApi: '',
        sessionStorageHost: '',
        forceUrl: '',
        discoveryUrl: 'https://db.test:9443/',
        discoveryConnection: { host: 'neo4j+s://db.test' } as any
      } as any,
      hostedUrl: 'https://browser.test/browser/',
      hasDiscoveryEndpoint: false,
      generateBoltUrlWithAllowedScheme: (s: string) => s
    })
    expect(own.isDone()).toBe(true)
    expect(merged?.host).toBe(BOLT)
    expect(merged?.SSOProviders?.map(p => p.issuer)).toEqual([
      'https://idp.db.test'
    ])
  })

  test.each([
    ['another path', `${SERVER}/uploads/discovery.json`],
    ['a query', `${SERVER}/?a=b`]
  ])(
    'a discoveryURL with %s is not fetched and supplies nothing',
    async (_case, discoveryUrl) => {
      const planted = nock(SERVER)
        .get(/.*/)
        .reply(200, discovery('https://idp.evil.test'))
      const merged = await getAndMergeDiscoveryData({
        action: {
          encrypted: false,
          requestedUseDb: '',
          restApi: '',
          sessionStorageHost: '',
          forceUrl: '',
          discoveryUrl
        } as any,
        hostedUrl: 'https://browser.test/browser/',
        hasDiscoveryEndpoint: false,
        generateBoltUrlWithAllowedScheme: (s: string) => s
      })
      expect(planted.isDone()).toBe(false)
      expect(merged?.SSOProviders ?? []).toEqual([])
      expect(merged?.host).toBeUndefined()
    }
  )
})
