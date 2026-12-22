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
import { Subject } from 'rxjs/Rx'

import reducer, * as currentUser from './currentUserDuck'
import bolt from 'services/bolt/bolt'
import { dehydrate } from 'services/duckUtils'
import { DB_META_DONE } from 'shared/modules/dbMeta/dbMetaDuck'

describe('user reducer current info', () => {
  test('handles unknown action type', () => {
    const action = {
      type: 'UNKNOWN'
    }
    const nextState = reducer(undefined, action)
    expect(dehydrate(nextState)).toEqual({ username: '', roles: [] })
  })
  test('should set info', () => {
    const action = {
      type: currentUser.UPDATE_CURRENT_USER,
      username: 'username',
      roles: ['king']
    }
    const nextState = reducer({ a: 'b' } as any, action)
    expect(nextState).toEqual({ username: 'username', roles: ['king'] })
  })
})

describe('User info actions', () => {
  test('should handle updating current user', () => {
    const username = 'username'
    const roles = 'roles'
    const expectedUser = { username, roles }
    expect(currentUser.updateCurrentUser(username, roles)).toEqual({
      type: currentUser.UPDATE_CURRENT_USER,
      ...expectedUser
    })
  })
})

describe('getCurrentUserEpic', () => {
  const record = (row: Record<string, unknown>) => ({
    keys: Object.keys(row),
    get: (key: string) => row[key]
  })
  const flushPromises = async () => {
    for (let i = 0; i < 10; i++) await Promise.resolve()
  }
  const startEpic = (version: string) => {
    const store = {
      getState: () => ({
        meta: { server: { version } },
        connections: { authEnabled: true }
      })
    }
    const action$ = new Subject<any>()
    const ofType = (type: string) => action$.filter(a => a.type === type)
    return { action$, epic$: currentUser.getCurrentUserEpic({ ofType }, store) }
  }
  const fetchUser = async (version: string, records: unknown[]) => {
    const read = jest
      .spyOn(bolt, 'backgroundWorkerlessRoutedRead')
      .mockResolvedValue({ records } as any)
    const { action$, epic$ } = startEpic(version)
    const emitted = epic$.take(1).toPromise()
    action$.next({ type: DB_META_DONE })
    return { action: await emitted, read }
  }
  afterEach(() => {
    jest.useRealTimers()
    jest.restoreAllMocks()
  })

  test.each([
    ['2026.10.2', ['PUBLIC', 'admin']],
    ['5.26.33', ['PUBLIC', 'reader']],
    ['5.26.33', null]
  ])('reads the roles the server reports on %s: %p', async (version, roles) => {
    const { action, read } = await fetchUser(version, [
      record({ username: 'alice', roles })
    ])

    expect(read).toHaveBeenCalledWith(
      'SHOW CURRENT USER YIELD user AS username, roles',
      { useDb: 'system' },
      expect.anything()
    )
    expect(action).toEqual(currentUser.updateCurrentUser('alice', roles))
  })

  test('uses the procedure on servers before 5.0', async () => {
    const { read } = await fetchUser('4.4.0', [
      record({ username: 'alice', roles: ['reader'] })
    ])

    expect(read).toHaveBeenCalledWith(
      'CALL dbms.showCurrentUser()',
      { useDb: 'system' },
      expect.anything()
    )
  })

  test('clears the user on an empty answer and still refreshes later', async () => {
    jest.useFakeTimers()
    const read = jest
      .spyOn(bolt, 'backgroundWorkerlessRoutedRead')
      .mockResolvedValueOnce({ records: [] } as any)
      .mockResolvedValueOnce({
        records: [record({ username: 'alice', roles: ['reader'] })]
      } as any)
    const { action$, epic$ } = startEpic('2026.10.2')
    const emitted: any[] = []
    epic$.subscribe((a: any) => emitted.push(a))

    action$.next({ type: DB_META_DONE })
    await flushPromises()
    expect(emitted).toEqual([{ type: currentUser.CLEAR }])

    jest.advanceTimersByTime(5001)
    action$.next({ type: DB_META_DONE })
    await flushPromises()
    expect(read).toHaveBeenCalledTimes(2)
    expect(emitted[1]).toEqual(
      currentUser.updateCurrentUser('alice', ['reader'])
    )
  })
})
