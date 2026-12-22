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
import neo4j, { Driver } from 'neo4j-driver'

import { createDriverOrFailFn } from './driverFactory'
import { KERBEROS, NATIVE, SSO } from 'services/bolt/boltHelpers'
import {
  isNonRoutingScheme,
  isNonSupportedRoutingSchemeError,
  toNonRoutingScheme
} from 'services/boltscheme.utils'
import { Connection } from 'shared/modules/connections/connectionsDuck'
import {
  SsoBearer,
  getSsoAuthToken,
  mayPresentBearer
} from 'shared/services/sso/ssoSession'
import { isBrowserError, isError } from 'shared/utils/typeguards'

interface GlobalDriversObject {
  getDirectDriver: () => Driver | null
  getRoutedDriver: () => Driver | null
  close: () => void
}

let _drivers: GlobalDriversObject | null = null

export const getGlobalDrivers = () => _drivers
export const setGlobalDrivers = (drivers: GlobalDriversObject) =>
  (_drivers = drivers)
export const unsetGlobalDrivers = () => (_drivers = null)

export const buildGlobalDriversObject = async (
  props: Connection,
  opts = {},
  failFn: (error: Error) => void = () => {}
): Promise<GlobalDriversObject> => {
  const driversObj: { direct?: Driver | null; routed?: Driver | null } = {}
  const auth = buildAuthObj(props)
  let routingSupported = !isNonRoutingScheme(props.host || '')

  // Scheme says routing should be supported
  // but in the Neo4j 3.X case, it might not be true.
  // We need to verify this.
  if (routingSupported) {
    try {
      const routed = createDriverOrFailFn(
        props.host || '',
        auth,
        opts,
        () => {}
      )
      routed && (await routed.verifyConnectivity({ database: 'system' }))
      routingSupported = true
    } catch (e) {
      if (e && isError(e)) {
        if (isBrowserError(e) && isNonSupportedRoutingSchemeError(e)) {
          routingSupported = false
        }
        failFn(e)
      }
    }
  }

  const getDirectDriver = (): Driver | null => {
    if (driversObj.direct) return driversObj.direct
    const directUrl = toNonRoutingScheme(props.host || '') || ''
    driversObj.direct = createDriverOrFailFn(directUrl, auth, opts, failFn)
    return driversObj.direct
  }
  const getRoutedDriver = (): Driver | null => {
    if (!routingSupported) return getDirectDriver()
    if (driversObj.routed) return driversObj.routed
    driversObj.routed = createDriverOrFailFn(
      props.host || '',
      auth,
      opts,
      failFn
    )
    return driversObj.routed
  }
  return {
    getDirectDriver,
    getRoutedDriver,
    close: () => {
      if (driversObj.direct) driversObj.direct.close()
      if (driversObj.routed) driversObj.routed.close()
    }
  }
}

export const buildAuthObj = (props: {
  authenticationMethod?: string
  host?: string | null
  password: string
  username: string
  ssoAuth?: SsoBearer | null
}) => {
  let auth
  if (props.authenticationMethod === KERBEROS) {
    auth = neo4j.auth.kerberos(props.password)
  } else if (props.authenticationMethod === SSO) {
    // The access token from the in-memory sign-in, as a bearer dispatched to its provider; never a password.
    // It goes only to the Bolt server the sign-in was started for, and never unencrypted when that was not.
    const sso = props.ssoAuth ?? getSsoAuthToken()
    if (!sso) throw new Error('No single sign-on session; sign in again.')
    if (!mayPresentBearer(sso.boltHost, props.host))
      throw new Error(
        'The single sign-on session is for another server or for an encrypted connection; sign in to this server.'
      )
    auth = neo4j.auth.custom('', sso.token, sso.realm, 'bearer')
  } else if (
    props.authenticationMethod === NATIVE ||
    !props.authenticationMethod
  ) {
    auth = neo4j.auth.basic(props.username, props.password)
  } else {
    auth = neo4j.auth.basic('', '')
  }
  return auth
}
