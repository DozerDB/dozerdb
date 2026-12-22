/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
import { sameCredentialServer } from './ssoSession'

// A password entered for one Bolt address may be used for another only when both name the same server (host and
// port) with the same encryption. Anything Browser cannot read as the same server counts as another server.
describe('a credential is bound to the server it was entered for', () => {
  test.each([
    [
      'host names in any letter case',
      'neo4j://DB.Example.test:7687',
      'neo4j://db.example.test:7687'
    ],
    ['scheme in any letter case', 'NEO4J+S://db.test', 'neo4j+s://db.test'],
    [
      'the default port written or left out',
      'neo4j://db.test',
      'bolt://db.test:7687'
    ],
    [
      'routing and direct schemes of the same encryption',
      'neo4j://db.test',
      'bolt://db.test'
    ],
    [
      'both encrypted, verified or self-signed',
      'neo4j+s://db.test',
      'bolt+ssc://db.test'
    ],
    [
      'IPv6 written in full or compressed',
      'bolt://[0:0:0:0:0:0:0:1]:7687',
      'neo4j://[::1]'
    ],
    [
      'an address without a scheme and a plain one',
      'db.test:7687',
      'neo4j://db.test'
    ],
    ['a user name in the address', 'neo4j://admin@db.test', 'neo4j://db.test']
  ])('same server: %s', (_case, enteredFor, target) => {
    expect(sameCredentialServer(enteredFor, target)).toBe(true)
  })

  test.each([
    ['another host', 'neo4j://db.test', 'neo4j://evil.test'],
    ['another port', 'neo4j://db.test:7687', 'neo4j://db.test:7688'],
    [
      'a port other than the default',
      'neo4j://db.test',
      'neo4j://db.test:7688'
    ],
    ['encrypted, then plain', 'neo4j+s://db.test', 'neo4j://db.test'],
    ['plain, then encrypted', 'bolt://db.test', 'bolt+s://db.test'],
    ['another IPv6 address', 'bolt://[::1]', 'bolt://[::2]'],
    ['IPv6 loopback and IPv4 loopback', 'bolt://[::1]', 'bolt://127.0.0.1'],
    [
      'a trailing dot (not read as the same name)',
      'neo4j://db.test.',
      'neo4j://db.test'
    ],
    ['a sub-domain', 'neo4j://db.test', 'neo4j://db.test.evil.test'],
    ['an address that is not a URL', 'neo4j://db.test', 'neo4j://'],
    ['no address', null, 'neo4j://db.test'],
    ['no target', 'neo4j://db.test', undefined]
  ])('another server: %s', (_case, enteredFor, target) => {
    expect(sameCredentialServer(enteredFor, target)).toBe(false)
  })
})
