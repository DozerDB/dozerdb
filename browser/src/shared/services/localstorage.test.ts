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
import * as ls from './localstorage'
import {
  ClientSettings,
  initialClientSettings
} from '../modules/dbMeta/dbMetaDuck'
import { GlobalState } from '../globalState'

jest.mock('lodash-es/debounce', () => (fn: any) => fn)

describe('localstorage', () => {
  test('getItem return items', () => {
    // Given
    const givenKey = 'myKey' as ls.LocalStorageKey
    const givenVal = 'myVal'
    const storage = {
      getItem: (key: string) => {
        expect(key).toEqual(ls.keyPrefix + givenKey)
        return JSON.stringify(givenVal)
      }
    } as Storage
    ls.setStorage(storage)

    // When
    const response = ls.getItem(givenKey)

    // Then
    expect(response).toEqual(givenVal)
  })

  test('setItem sets items', () => {
    // Given
    const givenKey = 'myKey'
    const givenVal = 'myVal'
    const storage = {
      setItem: (key, val) => {
        expect(key).toEqual(ls.keyPrefix + givenKey)
        expect(val).toEqual(JSON.stringify(givenVal))
      }
    } as Storage
    ls.setStorage(storage)

    // When
    const response = ls.setItem(givenKey, givenVal)

    // Then
    expect(response).toBeTruthy()
  })

  test('should fetch items from storage based on key input', () => {
    // Given
    const keys = ['key1', 'key2', 'key3'] as unknown as ls.LocalStorageKey[]
    const vals = {
      key1: 'hello',
      key2: [1, 2, 3]
    }
    const storage = {
      getItem: key => {
        return JSON.stringify(
          vals[key.substring(ls.keyPrefix.length) as 'key1' | 'key2']
        )
      }
    } as Storage
    ls.applyKeys(...keys)
    ls.setStorage(storage)

    // When
    const response = ls.getAll()

    // Then
    expect(response).toEqual(vals)
  })

  it('returns "settings" with the playImplicitInitCommands flag set true', () => {
    ls.applyKeys('settings')
    ls.setStorage({
      getItem: () => JSON.stringify({})
    } as Partial<Storage> as Storage)

    expect(ls.getAll()).toEqual(
      expect.objectContaining({
        settings: { playImplicitInitCommands: true }
      })
    )
  })

  describe('localstorage redux middleware', () => {
    const createAndInvokeMiddlewareWithRetainConnectionFlag = (
      retain: boolean,
      edition = 'enterprise'
    ) => {
      const setItemMock = jest.fn()
      ls.applyKeys('connections')
      ls.setStorage({
        setItem: setItemMock
      } as Partial<Storage> as Storage)

      const metaSettings: ClientSettings = {
        ...initialClientSettings,
        retainConnectionCredentials: retain
      }
      const state = {
        connections: {
          connectionsById: { $$discovery: { password: 'secret password' } }
        },
        meta: {
          server: {
            edition
          },
          settings: metaSettings
        }
      }

      const store = {
        getState: () => state,
        dispatch: jest.fn()
      }
      const next = jest.fn(action => action)
      const action = { type: 'some action' }

      ls.createReduxMiddleware()(store)(next)(action)

      return setItemMock
    }

    it('removes passwords from connection data if browser.retain_connection_credentials is false', () => {
      const setItemMock =
        createAndInvokeMiddlewareWithRetainConnectionFlag(false)

      expect(setItemMock).toHaveBeenCalledWith(
        'neo4j.connections',
        JSON.stringify({
          connectionsById: { $$discovery: { password: '' } }
        })
      )
    })

    it('retains passwords in connection data if browser.retain_connection_credentials is true', () => {
      const setItemMock =
        createAndInvokeMiddlewareWithRetainConnectionFlag(true)

      expect(setItemMock).toHaveBeenCalledWith(
        'neo4j.connections',
        JSON.stringify({
          connectionsById: { $$discovery: { password: 'secret password' } }
        })
      )
    })

    it.each(['community', 'enterprise'])(
      'never stores a single sign-on credential, even when a %s server lets Browser retain passwords',
      edition => {
        const setItemMock = jest.fn()
        ls.applyKeys('connections')
        ls.setStorage({ setItem: setItemMock } as Partial<Storage> as Storage)
        const state = {
          connections: {
            connectionsById: {
              $$discovery: {
                authenticationMethod: 'SSO',
                username: 'external_reader',
                password: 'sso-access-token-canary'
              }
            }
          },
          meta: {
            server: { edition },
            settings: {
              ...initialClientSettings,
              retainConnectionCredentials: true
            }
          }
        }
        ls.createReduxMiddleware()({
          getState: () => state,
          dispatch: jest.fn()
        } as any)(jest.fn(action => action))({ type: 'some action' })
        const stored = setItemMock.mock.calls
          .filter(([key]) => key === 'neo4j.connections')
          .map(([, value]) => value)
        expect(stored.length).toBeGreaterThan(0)
        for (const value of stored) {
          expect(value).not.toContain('sso-access-token-canary')
          expect(JSON.parse(value).connectionsById.$$discovery.password).toBe(
            ''
          )
        }
      }
    )

    it('stores single sign-on providers only with the server they were accepted for', () => {
      const setItemMock = jest.fn()
      ls.applyKeys('connections')
      ls.setStorage({ setItem: setItemMock } as Partial<Storage> as Storage)
      const own = { id: 'oidc-own', issuer: 'https://idp.db.test' }
      const forged = { id: 'oidc-own', issuer: 'https://idp.evil.test' }
      const state = {
        connections: {
          allConnectionIds: ['$$discovery'],
          connectionsById: {
            $$discovery: {
              id: '$$discovery',
              host: 'neo4j://evil.test:7687',
              SSOProviders: [forged],
              SSOProvidersFor: 'neo4j://evil.test:7687',
              linkHost: {
                remembered: {
                  id: '$$discovery',
                  host: 'neo4j://db.test:7687',
                  // A list from another server attached to the remembered connection is not written back.
                  SSOProviders: [forged],
                  SSOProvidersFor: 'neo4j://evil.test:7687'
                }
              }
            }
          }
        },
        meta: { server: {}, settings: initialClientSettings }
      }
      ls.createReduxMiddleware()({
        getState: () => state,
        dispatch: jest.fn()
      } as any)(jest.fn(action => action))({ type: 'some action' })
      const stored = setItemMock.mock.calls
        .filter(([key]) => key === 'neo4j.connections')
        .map(([, value]) => value)
      expect(stored.length).toBeGreaterThan(0)
      for (const value of stored) expect(value).not.toContain('idp.evil.test')

      // Its own server's list is stored with it.
      setItemMock.mockClear()
      state.connections.connectionsById.$$discovery = {
        id: '$$discovery',
        host: 'neo4j://db.test:7687',
        SSOProviders: [own],
        SSOProvidersFor: 'neo4j://db.test:7687'
      } as any
      ls.createReduxMiddleware()({
        getState: () => state,
        dispatch: jest.fn()
      } as any)(jest.fn(action => action))({ type: 'some action' })
      const kept = JSON.parse(
        setItemMock.mock.calls.find(([key]) => key === 'neo4j.connections')[1]
      ).connectionsById.$$discovery
      expect(kept.SSOProviders).toEqual([own])
      expect(kept.SSOProvidersFor).toBe('neo4j://db.test:7687')
    })

    const remembered = {
      id: '$$discovery',
      host: 'neo4j://db.test:7687',
      username: 'neo4j',
      password: 'saved-password',
      requestedUseDb: 'movies'
    }
    it.each([
      [true, remembered],
      [false, remembered],
      [true, null]
    ])(
      'stores the connection remembered before a link until the user connects to the linked server (retain %s)',
      (retainConnectionCredentials, before) => {
        const setItemMock = jest.fn()
        ls.applyKeys('connections')
        ls.setStorage({ setItem: setItemMock } as Partial<Storage> as Storage)
        const state = {
          connections: {
            allConnectionIds: ['$$discovery'],
            connectionsById: {
              $$discovery: {
                id: '$$discovery',
                host: 'neo4j://attacker.test:7687',
                username: 'admin',
                password: '',
                requestedUseDb: 'other',
                SSOProviders: [{ id: 'oidc-attacker-copy' }],
                SSOError:
                  'Single sign-on to neo4j://attacker.test:7687 was not started automatically',
                linkHost: { remembered: before }
              }
            }
          },
          meta: {
            server: { edition: 'enterprise' },
            settings: { ...initialClientSettings, retainConnectionCredentials }
          }
        }
        ls.createReduxMiddleware()({
          getState: () => state,
          dispatch: jest.fn()
        } as any)(jest.fn(action => action))({ type: 'some action' })
        const stored = setItemMock.mock.calls
          .filter(([key]) => key === 'neo4j.connections')
          .map(([, value]) => value)
        expect(stored.length).toBeGreaterThan(0)
        for (const value of stored) {
          expect(value).not.toContain('attacker.test')
          expect(value).not.toContain('admin')
          expect(value).not.toContain('linkHost')
          const connections = JSON.parse(value)
          if (before) {
            expect(connections.connectionsById.$$discovery).toEqual({
              ...before,
              password: retainConnectionCredentials ? before.password : ''
            })
          } else {
            expect(connections.connectionsById).toEqual({})
            expect(connections.allConnectionIds).toEqual([])
          }
        }
      }
    )

    const existingHistory = ['history item']

    const createAndInvokeMiddlewareWithRetainHistoryFlag = ({
      retain = false,
      edition = 'enterprise',
      version = '4.3.0'
    }: {
      retain?: boolean
      edition?: string
      version?: string
    }) => {
      const setItemMock = jest.fn()
      ls.applyKeys('history')
      ls.setStorage({
        setItem: setItemMock
      } as Partial<Storage> as Storage)

      const metaSettings: ClientSettings = {
        ...initialClientSettings,
        retainEditorHistory: retain
      }
      const state = {
        history: existingHistory,
        meta: {
          server: {
            version,
            edition
          },
          settings: metaSettings
        },
        connections: {
          connectionsById: { $$discovery: { password: 'secret password' } }
        }
      }

      const store = {
        getState: () => state,
        dispatch: jest.fn()
      }
      const next = jest.fn(action => action)
      const action = { type: 'some action' }

      ls.createReduxMiddleware()(store)(next)(action)

      return setItemMock
    }

    it('removes history from data if browser.retain_editor_history is false', () => {
      const setItemMock = createAndInvokeMiddlewareWithRetainHistoryFlag({
        retain: false
      })

      expect(setItemMock).toHaveBeenCalledWith(
        'neo4j.history',
        JSON.stringify([])
      )
    })

    it('retains history from data if browser.retain_editor_history is true', () => {
      const setItemMock = createAndInvokeMiddlewareWithRetainHistoryFlag({
        retain: true
      })

      expect(setItemMock).toHaveBeenCalledWith(
        'neo4j.history',
        JSON.stringify(existingHistory)
      )
    })

    it('removes history from data if browser.retain_editor_history is undefined and server version is >= 4.3.0', () => {
      const setItemMock = createAndInvokeMiddlewareWithRetainHistoryFlag({})

      expect(setItemMock).toHaveBeenCalledWith(
        'neo4j.history',
        JSON.stringify([])
      )
    })

    it('retains history from data if browser.retain_editor_history is undefined and server version is < 4.3.0', () => {
      const setItemMock = createAndInvokeMiddlewareWithRetainHistoryFlag({
        version: '4.2.0'
      })

      expect(setItemMock).toHaveBeenCalledWith(
        'neo4j.history',
        JSON.stringify(existingHistory)
      )
    })

    it('retains history from data if browser.retain_editor_history is undefined and server edition is not enterprise', () => {
      const setItemMock = createAndInvokeMiddlewareWithRetainHistoryFlag({
        edition: 'community'
      })

      expect(setItemMock).toHaveBeenCalledWith(
        'neo4j.history',
        JSON.stringify(existingHistory)
      )
    })
  })
})
