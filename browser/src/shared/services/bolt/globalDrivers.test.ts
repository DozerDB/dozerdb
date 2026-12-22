/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
import { buildAuthObj } from './globalDrivers'
import { NATIVE, SSO } from './boltHelpers'
import { clearSsoSession, setSsoSession } from 'shared/services/sso/ssoSession'

// Connection properties as the main thread and the Cypher workers pass them.
const build = (props: Record<string, unknown>) =>
  buildAuthObj(props as unknown as Parameters<typeof buildAuthObj>[0])

describe('database credentials', () => {
  afterEach(() => clearSsoSession())

  test('single sign-on presents the in-memory access token as a bearer to its provider realm', () => {
    setSsoSession({
      accessToken: 'access-token-canary',
      providerId: 'oidc-fixture',
      issuer: 'https://idp.test/realms/dozer',
      clientId: 'dozer-browser',
      tokenEndpoint: 'https://idp.test/token',
      tokenParams: {},
      subject: 'subject',
      username: 'external_reader',
      boltHost: 'neo4j+s://db.test:7687'
    })
    const auth = build({
      authenticationMethod: SSO,
      host: 'neo4j+s://db.test:7687',
      username: 'external_reader',
      password: ''
    })
    expect(auth).toEqual(
      expect.objectContaining({
        scheme: 'bearer',
        credentials: 'access-token-canary',
        realm: 'oidc-fixture'
      })
    )
  })

  test('single sign-on without a session never falls back to a password', () => {
    expect(() =>
      build({
        authenticationMethod: SSO,
        host: 'neo4j+s://db.test:7687',
        username: 'external_reader',
        password: 'not-a-token'
      })
    ).toThrow(/sign in/)
  })

  test('the bearer is presented only to the Bolt server its sign-in was started for', () => {
    setSsoSession({
      accessToken: 'access-token-canary',
      providerId: 'oidc-fixture',
      issuer: 'https://idp.test/realms/dozer',
      clientId: 'dozer-browser',
      tokenEndpoint: 'https://idp.test/token',
      tokenParams: {},
      subject: 'subject',
      username: 'external_reader',
      boltHost: 'neo4j+s://db.test:7687'
    })
    const to = (host: string) =>
      build({
        authenticationMethod: SSO,
        host,
        username: 'external_reader',
        password: ''
      })
    for (const other of [
      'neo4j+s://attacker.test:7687',
      'neo4j+s://db.test:7688',
      'neo4j+s://db.test.attacker.test:7687'
    ])
      expect(() => to(other)).toThrow(/sign in/)
    // The same server under another scheme or with the default port is the same target.
    for (const same of [
      'bolt+s://db.test:7687',
      'neo4j+s://DB.test',
      'neo4j+s://db.test:7687?policy=x'
    ])
      expect(to(same)).toEqual(
        expect.objectContaining({ credentials: 'access-token-canary' })
      )
  })

  test('a bearer obtained for an encrypted connection is never sent over an unencrypted one', () => {
    const signedInFor = (boltHost: string) =>
      setSsoSession({
        accessToken: 'access-token-canary',
        providerId: 'oidc-fixture',
        issuer: 'https://idp.test/realms/dozer',
        clientId: 'dozer-browser',
        tokenEndpoint: 'https://idp.test/token',
        tokenParams: {},
        subject: 'subject',
        username: 'external_reader',
        boltHost
      })
    const to = (host: string) =>
      build({
        authenticationMethod: SSO,
        host,
        username: 'external_reader',
        password: ''
      })
    signedInFor('neo4j+s://db.test:7687')
    for (const plain of ['neo4j://db.test:7687', 'bolt://db.test:7687'])
      expect(() => to(plain)).toThrow(/sign in/)
    expect(to('bolt+ssc://db.test:7687')).toEqual(
      expect.objectContaining({ credentials: 'access-token-canary' })
    )
    // A worker handed the bearer applies the same rule.
    expect(() =>
      build({
        authenticationMethod: SSO,
        host: 'bolt://db.test:7687',
        username: 'external_reader',
        password: '',
        ssoAuth: {
          token: 'access-token-canary',
          realm: 'oidc-fixture',
          boltHost: 'neo4j+s://db.test:7687'
        }
      })
    ).toThrow(/sign in/)
    // A sign-in started for an unencrypted connection may move to an encrypted one.
    signedInFor('neo4j://db.test:7687')
    expect(to('neo4j+s://db.test:7687')).toEqual(
      expect.objectContaining({ credentials: 'access-token-canary' })
    )
  })

  test('a Cypher worker builds the bearer it was handed only for the server it was bound to', () => {
    // Workers have no session of their own: they receive the bearer and its server in memory.
    const handed = {
      token: 'access-token-canary',
      realm: 'oidc-fixture',
      boltHost: 'neo4j+s://db.test:7687'
    }
    const worker = (host: string, ssoAuth: unknown) =>
      build({
        authenticationMethod: SSO,
        host,
        username: 'external_reader',
        password: '',
        ssoAuth
      })
    expect(worker('neo4j+s://db.test:7687', handed)).toEqual(
      expect.objectContaining({
        scheme: 'bearer',
        credentials: 'access-token-canary',
        realm: 'oidc-fixture'
      })
    )
    expect(() => worker('neo4j+s://attacker.test:7687', handed)).toThrow(
      /sign in/
    )
    expect(() =>
      worker('neo4j+s://db.test:7687', { token: 'x', realm: 'oidc-fixture' })
    ).toThrow(/sign in/)
  })

  test('native authentication is unchanged', () => {
    expect(
      buildAuthObj({
        authenticationMethod: NATIVE,
        username: 'neo4j',
        password: 'pw'
      })
    ).toEqual(
      expect.objectContaining({
        scheme: 'basic',
        principal: 'neo4j',
        credentials: 'pw'
      })
    )
  })
})
