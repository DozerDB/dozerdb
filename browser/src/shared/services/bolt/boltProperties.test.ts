/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
import bolt from './bolt'
import * as boltConnection from './boltConnection'
import { setupBoltWorker } from './setup-bolt-worker'
import { NATIVE } from 'services/bolt/boltHelpers'

// What Browser hands its Cypher workers with each request: the connection it currently holds. A connection
// attempt overtaken by a disconnect and a newer connection never decides what the workers get.
jest.mock('./boltConnection', () => ({
  ...jest.requireActual('./boltConnection'),
  openConnection: jest.fn(),
  closeGlobalConnection: jest.fn()
}))
jest.mock('./setup-bolt-worker', () => ({
  setupBoltWorker: jest.fn(() => Promise.resolve({})),
  addTypesAsField: jest.fn()
}))

const open = boltConnection.openConnection as jest.Mock
/** The worker payload of the last request setupBoltWorker(pool, id, payload, onLost) was asked to run. */
function lastWorkerPayload(): { connectionProperties: { host?: string } } {
  const calls = (setupBoltWorker as jest.Mock).mock.calls
  const [, , payload] = calls[calls.length - 1]
  return payload
}
/** The connection properties Browser hands the workers with its next request. */
const handed = () => {
  bolt.routedReadTransaction('RETURN 1', {})
  return lastWorkerPayload().connectionProperties
}

const connection = (host: string) =>
  ({
    host,
    username: 'neo4j',
    password: 'pw-canary',
    authenticationMethod: NATIVE
  }) as any

test('a connection attempt that fails after a newer connection opened leaves the newer one in place', async () => {
  let failStale: (e: Error) => void = () => undefined
  open.mockReturnValueOnce(
    new Promise((_resolve, reject) => (failStale = reject))
  )
  const stale = bolt.openConnection(connection('bolt://stale.test:7687'))
  bolt.closeConnection()
  open.mockResolvedValueOnce(undefined)
  await bolt.openConnection(connection('bolt://current.test:7687'))
  failStale(new Error('late failure'))
  await expect(stale).rejects.toBeDefined()
  expect(handed().host).toBe('bolt://current.test:7687')
})

test('a connection attempt that succeeds after a disconnect never becomes what the workers get', async () => {
  let succeedStale: () => void = () => undefined
  open.mockReturnValueOnce(
    new Promise<void>(resolve => (succeedStale = resolve))
  )
  const stale = bolt.openConnection(connection('bolt://stale.test:7687'))
  bolt.closeConnection()
  succeedStale()
  await expect(stale).rejects.toBeDefined()
  expect(handed().host).toBeUndefined()
})
