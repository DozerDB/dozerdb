/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
import { render } from '@testing-library/react'
import React from 'react'

import Disconnect from './DisconnectFrame'
import { handleServerCommand } from 'shared/modules/commands/helpers/server'
import {
  clearSsoSession,
  hasSsoSession,
  setSsoSession
} from 'shared/services/sso/ssoSession'

// Disconnecting from the database is not signing out of the identity provider, and it does not revoke a token
// already issued: the disconnect frame says which of these happened.
const ISSUER = 'https://idp.test:8443/realms/dozer'

function signedIn() {
  setSsoSession({
    accessToken: 'access-canary',
    refreshToken: 'refresh-canary',
    providerId: 'oidc-fixture',
    issuer: ISSUER,
    clientId: 'dozer-browser',
    tokenEndpoint: `${ISSUER}/token`,
    tokenParams: {},
    subject: 'subject-reader',
    username: 'external_reader',
    boltHost: 'neo4j+s://db.test:7687'
  })
}

beforeEach(() => clearSsoSession())

test(':server disconnect with a single sign-on session records what it ended, without a token', () => {
  signedIn()
  const put = jest.fn()
  handleServerCommand({ cmd: ':server disconnect', type: 'execute' }, put, {
    getState: () => ({})
  })
  expect(hasSsoSession()).toBe(false)
  const frame = put.mock.calls
    .map(([action]) => action.state)
    .find(frame => frame?.type === 'disconnect')
  expect(frame.endedSingleSignOn).toEqual({ identityProvider: 'idp.test:8443' })
  expect(JSON.stringify(put.mock.calls)).not.toContain('canary')
})

test(':server disconnect without a single sign-on session says nothing about one', () => {
  const put = jest.fn()
  handleServerCommand({ cmd: ':server disconnect', type: 'execute' }, put, {
    getState: () => ({})
  })
  const frame = put.mock.calls
    .map(([action]) => action.state)
    .find(frame => frame?.type === 'disconnect')
  expect(frame.endedSingleSignOn).toBeUndefined()
})

test('the disconnect frame distinguishes the database disconnect from identity provider sign-out and token expiry', () => {
  const { container } = render(
    <Disconnect
      frame={{ endedSingleSignOn: { identityProvider: 'idp.test:8443' } }}
      activeConnectionData={null}
    />
  )
  const text = (container.textContent || '').replace(/\s+/g, ' ')
  expect(text).toContain('You are disconnected from the server')
  expect(text).toContain('Browser has forgotten your single sign-on tokens')
  expect(text).toContain('still signed in at idp.test:8443')
  expect(text).toContain('valid at the database until it expires')
})

test('a native disconnect frame is unchanged', () => {
  const { container } = render(
    <Disconnect frame={{}} activeConnectionData={null} />
  )
  expect(container.textContent).toContain(
    'You are disconnected from the server'
  )
  expect(container.textContent).not.toContain('single sign-on')
})
