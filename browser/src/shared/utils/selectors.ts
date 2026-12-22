import { gte } from 'semver'
import { stripScheme } from 'services/boltscheme.utils'
import { GlobalState } from 'shared/globalState'
import {
  getConnectedHost,
  getUseDb
} from 'shared/modules/connections/connectionsDuck'
import {
  Database,
  findDatabaseByNameOrAlias,
  getDatabases,
  getSemanticVersion,
  NAME,
  SYSTEM_DB,
  VERSION_FOR_CLUSTER_ROLE_IN_SHOW_DB
} from 'shared/modules/dbMeta/dbMetaDuck'

export function getCurrentDatabase(state: GlobalState): Database | null {
  const dbName = getUseDb(state)
  if (dbName) {
    return findDatabaseByNameOrAlias(state, dbName) ?? null
  }

  return null
}

export function isSystemOrCompositeDb(db: Database): boolean {
  return db?.name === SYSTEM_DB || db?.type === 'composite'
}

export const getClusterRoleForCurrentDb = (state: GlobalState) => {
  const version = getSemanticVersion(state)
  if (!version) return null

  if (gte(version, VERSION_FOR_CLUSTER_ROLE_IN_SHOW_DB)) {
    // In a cluster setup, there are many databases with the same name, often one per member
    // So our "cluster role" is the role we have on the database that lives
    // at the adress we're connected to
    const dbName = getUseDb(state)
    const host = getConnectedHost(state)
    if (dbName && host) {
      const databases = getDatabases(state)
      const currentDb = databases
        .filter(db => db.address === stripScheme(host))
        .find(database => database.name === dbName)
      return currentDb?.role
    } else {
      return null
    }
  } else {
    return state[NAME].role
  }
}
