/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
import {
  closeGlobalConnection,
  ensureConnection,
  openConnection
} from './boltConnection'
import { createDriverOrFailFn } from './driverFactory'
import { getGlobalDrivers } from './globalDrivers'
import { SSO } from 'services/bolt/boltHelpers'

// Drivers are replaced by fakes whose connectivity check the test answers; everything else is Browser's own
// connection code, as the main page and each Cypher worker run it.
jest.mock('./driverFactory', () => ({ createDriverOrFailFn: jest.fn() }))

const createDriver = createDriverOrFailFn as jest.Mock
// A direct address: one driver per connection, checked once.
const HOST = 'bolt://db.test:7687'

type FakeDriver = {
  auth: { credentials?: string }
  close: jest.Mock
  verifyConnectivity: jest.Mock
  session: jest.Mock
}

function drivers(verify: () => Promise<unknown> = () => Promise.resolve()) {
  const made: FakeDriver[] = []
  createDriver.mockImplementation((_url: string, auth: any) => {
    const driver: FakeDriver = {
      auth,
      close: jest.fn(),
      verifyConnectivity: jest.fn(verify),
      session: jest.fn(() => ({ close: jest.fn() }))
    }
    made.push(driver)
    return driver
  })
  return made
}

const signedIn = (token: string) =>
  ({
    host: HOST,
    username: 'external_reader',
    password: '',
    authenticationMethod: SSO,
    ssoAuth: { token, realm: 'oidc-fixture', boltHost: HOST }
  }) as any

beforeEach(() => {
  closeGlobalConnection()
  createDriver.mockReset()
})

describe('drivers follow the connection they were opened for', () => {
  test('a connection that completes after a disconnect is closed and never becomes the connection', async () => {
    let answer: () => void = () => undefined
    const made = drivers(
      () => new Promise<void>(resolve => (answer = () => resolve()))
    )
    const opening = openConnection(signedIn('access-1'))
    await new Promise(resolve => setTimeout(resolve, 0))
    closeGlobalConnection()
    answer()
    await expect(opening).rejects.toBeDefined()
    expect(getGlobalDrivers()).toBeNull()
    expect(made.length).toBe(1)
    expect(made[0].close).toHaveBeenCalled()
  })

  test('a Cypher worker replaces drivers built with an earlier bearer when a request carries the renewed one', async () => {
    const made = drivers()
    await ensureConnection(signedIn('access-1'), {}, () => undefined)
    expect(made.map(d => d.auth.credentials)).toEqual(['access-1'])
    await ensureConnection(signedIn('access-1'), {}, () => undefined)
    expect(made.length).toBe(1)
    await ensureConnection(signedIn('access-2'), {}, () => undefined)
    expect(made.map(d => d.auth.credentials)).toEqual(['access-1', 'access-2'])
    expect(made[0].close).toHaveBeenCalled()
    expect(made[1].close).not.toHaveBeenCalled()
  })

  test('a Cypher worker replaces drivers built for another user', async () => {
    const made = drivers()
    const native = (username: string) =>
      ({
        host: HOST,
        username,
        password: 'pw-canary',
        authenticationMethod: 'NATIVE'
      }) as any
    await ensureConnection(native('alice'), {}, () => undefined)
    await ensureConnection(native('bob'), {}, () => undefined)
    expect(made.length).toBe(2)
    expect(made[0].close).toHaveBeenCalled()
  })
})
