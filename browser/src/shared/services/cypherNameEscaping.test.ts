/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
import { escapeCypherIdentifier, unescapeCypherIdentifier } from './utils'
import { mapParamToCypherStatement } from './commandUtils'
import {
  activateUser,
  addRoleToUser,
  createDatabaseUser,
  deleteUser,
  removeRoleFromUser,
  suspendUser
} from 'shared/modules/cypher/boltUserHelper'
import { killQueriesProcedure } from 'shared/modules/cypher/queriesProcedureHelper'
import { getDbClusterRole } from 'shared/modules/features/versionedFeatures'
import { sysinfoQuery } from 'browser/modules/Stream/SysInfoFrame/sysinfoHelpers'

// The server replaces every \uXXXX escape in a statement before it lexes it, inside backtick identifiers and string
// literals too. A name that holds a literal "\u0060" would therefore close its backtick identifier early and let the
// rest of the name run as Cypher. Browser writes each backslash of a name as \u005c (Neo4j 2026.11.0's rule) and then
// doubles backticks, so the server reads back exactly the stored name. The expected strings are worked by hand.
const BS = '\\'

describe('names Browser builds into Cypher identifiers', () => {
  test.each([
    ['Label', 'Label'],
    ['Label Space', '`Label Space`'],
    ['Label`Backtick', '`Label``Backtick`'],
    [`a${BS}u0060b`, `\`a${BS}u005cu0060b\``],
    [`ends${BS}`, `\`ends${BS}u005c\``],
    [`a\`${BS}b`, `\`a\`\`${BS}u005cb\``],
    [`${BS}${BS}`, `\`${BS}u005c${BS}u005c\``]
  ])('%s is written as %s', (name, written) => {
    expect(escapeCypherIdentifier(name)).toEqual(written)
  })

  test('a label that hides Cypher behind \\u0060 stays one identifier', () => {
    const label = `AEsc${BS}u0060) WITH count(*) AS c CREATE (:InjectedClause) //`

    expect(escapeCypherIdentifier(label)).toEqual(
      `\`AEsc${BS}u005cu0060) WITH count(*) AS c CREATE (:InjectedClause) //\``
    )
  })

  test.each([
    'Label',
    'Label Space',
    'Label`Backtick',
    `a${BS}u0060b`,
    `ends${BS}`,
    `a\`${BS}b`,
    `${BS}${BS}`,
    '`lead',
    'trail`',
    '`'
  ])('%s survives being written and read back (the :use command)', name => {
    expect(unescapeCypherIdentifier(escapeCypherIdentifier(name))).toEqual(name)
  })
})

describe('user and role names in the user administration commands', () => {
  const user = `u${BS}u0060 x`
  const role = `r${BS}u0060`
  const u = `\`u${BS}u005cu0060 x\``
  const r = `\`r${BS}u005cu0060\``

  test('every command writes the names with the backslash rule', () => {
    expect(
      createDatabaseUser({ username: user, forcePasswordChange: true }, true)
    ).toEqual(`CREATE USER ${u} SET PASSWORD $password CHANGE  REQUIRED`)
    expect(deleteUser(user, true)).toEqual(`DROP USER ${u}`)
    expect(addRoleToUser(user, role, true)).toEqual(`GRANT ROLE ${r} TO ${u}`)
    expect(removeRoleFromUser(role, user, true)).toEqual(
      `REVOKE ROLE ${r} FROM ${u}`
    )
    expect(activateUser(user, true)).toEqual(
      `ALTER USER ${u} SET STATUS ACTIVE`
    )
    expect(suspendUser(user, true)).toEqual(
      `ALTER USER ${u} SET STATUS SUSPENDED`
    )
  })

  test('a backtick in a user name is doubled', () => {
    expect(deleteUser('a`b', true)).toEqual('DROP USER `a``b`')
  })
})

describe('database names in string literals', () => {
  const db = `d"b${BS}u0022`
  const literal = `"d${BS}"b${BS}${BS}u0022"`

  test('the cluster role query quotes the database name', () => {
    const state: any = {
      meta: { server: { version: '5.26.0' } },
      connections: { useDb: db }
    }
    expect(getDbClusterRole(state)).toEqual(
      `SHOW DATABASES YIELD role, name WHERE name = ${literal}`
    )
  })

  test('the sysinfo query quotes the metric names that hold the database name', () => {
    const query = sysinfoQuery({
      databaseName: db,
      namespacesEnabled: true,
      metricsPrefix: 'neo4j'
    })
    expect(query).toContain(
      `CALL dbms.queryJmx("neo4j.metrics:name=neo4j.database.d${BS}"b${BS}${BS}u0022.transaction.peak_concurrent")`
    )
  })
})

describe('query ids in the kill command', () => {
  test('each id is a string literal with the backslash rule', () => {
    expect(killQueriesProcedure(['query-1', `q"${BS}u0022`])).toEqual(
      `CALL dbms.killQueries(["query-1","q${BS}"${BS}${BS}u0022"])`
    )
  })
})

describe('parameter names in the :param command', () => {
  test('a quoted name is written with the backslash rule', () => {
    expect(mapParamToCypherStatement(`"p${BS}u0060 x"`, '1')).toEqual(
      `RETURN 1 as \`p${BS}u005cu0060 x\``
    )
  })

  test('a backtick in a quoted name is doubled', () => {
    expect(mapParamToCypherStatement('"a`b"', '1')).toEqual(
      'RETURN 1 as `a``b`'
    )
  })

  test('a single-quoted name is written as the name', () => {
    expect(mapParamToCypherStatement("'p x'", '1')).toEqual('RETURN 1 as `p x`')
  })

  test.each([
    ['"', 'p x'],
    ["'", 'p x'],
    ["'", 'a`b'],
    ["'", `p${BS}u0060 x`],
    ["'", '`lead']
  ])(
    'a name in %s quotes survives being written and read back: %s',
    (quote, name) => {
      const written = mapParamToCypherStatement(`${quote}${name}${quote}`, '1')

      expect(
        unescapeCypherIdentifier(written.replace(/^RETURN 1 as /, ''))
      ).toEqual(name)
    }
  )
})
