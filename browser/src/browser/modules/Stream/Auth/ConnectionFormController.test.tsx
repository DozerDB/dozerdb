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
import { fireEvent, render } from '@testing-library/react'
import React from 'react'

import { ConnectionFormController } from './ConnectionFormController'
import { NATIVE, NO_AUTH, SSO } from 'services/bolt/boltHelpers'

// The form checks whether the server is reachable; these tests have no server, so the check never answers.
jest.mock('neo4j-driver', () => ({
  ...jest.requireActual('neo4j-driver'),
  hasReachableServer: () => new Promise(() => undefined)
}))

test('should print correct state for retaining credentials', async () => {
  const bus = {
    self: jest.fn((_x, _y, cb) => cb({ success: true })),
    send: jest.fn()
  }
  const updateConnection = jest.fn()
  const connectedByUser = jest.fn()
  const setActiveConnection = jest.fn()
  const executeInitCmd = jest.fn()
  const host = 'my-host'
  const username = 'my-username'
  let storeCredentials = true // initial default value
  let activeConnectionData = null
  let activeConnection = null
  const frame = {}
  const error = jest.fn()

  // When
  const { rerender, getByText, getByTestId } = render(
    <ConnectionFormController
      frame={frame}
      error={error}
      bus={bus}
      activeConnectionData={activeConnectionData}
      activeConnection={activeConnection}
      storeCredentials={storeCredentials}
      updateConnection={updateConnection}
      connectedByUser={connectedByUser}
      setActiveConnection={setActiveConnection}
      executeInitCmd={executeInitCmd}
      isConnected={false}
      allowedSchemes={['neo4j']}
      allowedAuthMethods={[NATIVE, NO_AUTH]}
    />
  )

  // Then form should be there
  expect(getByText(/connect url/i)).toBeDefined()

  // Fill form and click connect
  fireEvent.change(getByTestId('boltaddress'), { target: { value: host } })
  fireEvent.change(getByTestId('username'), { target: { value: username } })
  fireEvent.change(getByTestId('password'), { target: { value: 'xxx' } })
  fireEvent.click(getByTestId('connect'))

  // When faking propagation
  activeConnection = true
  activeConnectionData = {
    username,
    host,
    authEnabled: true
  }
  rerender(
    <ConnectionFormController
      frame={frame}
      bus={bus}
      activeConnectionData={activeConnectionData}
      activeConnection={activeConnection}
      storeCredentials={storeCredentials}
      updateConnection={updateConnection}
      connectedByUser={connectedByUser}
      setActiveConnection={setActiveConnection}
      executeInitCmd={executeInitCmd}
      isConnected={true}
      allowedSchemes={['neo4j']}
      allowedAuthMethods={[NATIVE, NO_AUTH]}
    />
  )

  // Then
  expect(getByText(/my-username/i)).toBeDefined()
  expect(getByText(/neo4j:\/\/my-host/i)).toBeDefined()
  expect(
    getByText(/Connection credentials are\sstored in your web browser./i)
  ).toBeDefined()

  // When not storing credentials anymore
  storeCredentials = false
  rerender(
    <ConnectionFormController
      frame={frame}
      bus={bus}
      activeConnectionData={activeConnectionData}
      activeConnection={activeConnection}
      storeCredentials={storeCredentials}
      updateConnection={updateConnection}
      connectedByUser={connectedByUser}
      setActiveConnection={setActiveConnection}
      executeInitCmd={executeInitCmd}
      isConnected={true}
      allowedSchemes={['neo4j']}
      allowedAuthMethods={[NATIVE, NO_AUTH]}
    />
  )

  // Then
  expect(getByText(/my-username/i)).toBeDefined()
  expect(getByText(/neo4j:\/\/my-host/i)).toBeDefined()
  expect(
    getByText(/Connection credentials are\snot\sstored in your web browser./i)
  ).toBeDefined()
})

const formProps = () => ({
  frame: {},
  error: jest.fn(),
  bus: {
    self: jest.fn((_x: unknown, _y: unknown, cb: any) => cb({ success: true })),
    send: jest.fn()
  },
  activeConnectionData: null,
  activeConnection: null,
  storeCredentials: true,
  updateConnection: jest.fn(),
  connectedByUser: jest.fn(),
  setActiveConnection: jest.fn(),
  executeInitCmd: jest.fn(),
  isConnected: false,
  allowedSchemes: ['neo4j'],
  allowedAuthMethods: [NATIVE, NO_AUTH]
})

test('the user connecting on the form makes that server the remembered one', () => {
  const props = formProps()
  const { getByTestId } = render(<ConnectionFormController {...props} />)
  fireEvent.change(getByTestId('boltaddress'), {
    target: { value: 'linked.test' }
  })
  fireEvent.change(getByTestId('username'), { target: { value: 'reader' } })
  fireEvent.change(getByTestId('password'), { target: { value: 'typed' } })
  fireEvent.click(getByTestId('connect'))
  expect(props.connectedByUser).toHaveBeenCalledWith(
    expect.objectContaining({
      host: 'neo4j://linked.test',
      username: 'reader',
      password: 'typed'
    })
  )
  expect(props.updateConnection).not.toHaveBeenCalled()
})

test('a connection the form makes on its own (no authentication) does not replace the remembered server', () => {
  const props = {
    ...formProps(),
    discoveredData: {
      host: 'neo4j://linked.test',
      authenticationMethod: NO_AUTH
    }
  }
  render(<ConnectionFormController {...props} />)
  expect(props.bus.self).toHaveBeenCalled()
  expect(props.connectedByUser).not.toHaveBeenCalled()
  expect(props.updateConnection).toHaveBeenCalledWith(
    expect.objectContaining({ host: 'neo4j://linked.test' })
  )
})

describe('a link that preselects no authentication', () => {
  const REMEMBERED = 'neo4j://localhost:7687'
  afterEach(() => window.history.replaceState({}, '', '/'))

  test('does not connect to a server named only by the link until the user clicks connect', () => {
    window.history.replaceState(
      {},
      '',
      `/browser/?dbms=${encodeURIComponent(
        'neo4j://evil.test:7687'
      )}&preselectAuthMethod=NO_AUTH`
    )
    const props = {
      ...formProps(),
      hostingBoltServer: REMEMBERED,
      discoveredData: {
        host: 'neo4j://evil.test:7687',
        linkHost: { remembered: { host: REMEMBERED } }
      }
    }
    const { getByTestId } = render(<ConnectionFormController {...props} />)
    expect(props.bus.self).not.toHaveBeenCalled()
    // The form shows the link's server; connecting is the user's choice.
    expect((getByTestId('boltaddress') as HTMLInputElement).value).toContain(
      'evil.test:7687'
    )
    fireEvent.click(getByTestId('connect'))
    expect(props.bus.self).toHaveBeenCalledWith(
      'connections/CONNECT',
      expect.objectContaining({ host: 'neo4j://evil.test:7687' }),
      expect.anything()
    )
  })

  test('still connects on its own to the server that served Browser', () => {
    window.history.replaceState(
      {},
      '',
      `/browser/?dbms=${encodeURIComponent(
        REMEMBERED
      )}&preselectAuthMethod=NO_AUTH`
    )
    const props = {
      ...formProps(),
      hostingBoltServer: REMEMBERED,
      discoveredData: {
        host: REMEMBERED,
        linkHost: { remembered: null }
      }
    }
    render(<ConnectionFormController {...props} />)
    expect(props.bus.self).toHaveBeenCalledWith(
      'connections/CONNECT',
      expect.objectContaining({ host: REMEMBERED }),
      expect.anything()
    )
  })

  test('still connects on its own to the remembered server', () => {
    window.history.replaceState({}, '', '/browser/?preselectAuthMethod=NO_AUTH')
    const props = {
      ...formProps(),
      hostingBoltServer: null,
      discoveredData: {
        host: 'neo4j://remembered.test:7687',
        linkHost: { remembered: { host: 'neo4j://remembered.test:7687' } }
      }
    }
    render(<ConnectionFormController {...props} />)
    expect(props.bus.self).toHaveBeenCalledWith(
      'connections/CONNECT',
      expect.objectContaining({ host: 'neo4j://remembered.test:7687' }),
      expect.anything()
    )
  })
})

test('editing the address to another server empties the password the form was opened with', () => {
  const props = {
    ...formProps(),
    discoveredData: {
      host: 'neo4j://localhost:7687',
      username: 'neo4j',
      password: 'remembered-password',
      authenticationMethod: NATIVE
    }
  }
  const { getByTestId } = render(<ConnectionFormController {...props} />)
  fireEvent.change(getByTestId('boltaddress'), {
    target: { value: 'evil.test:7687' }
  })
  expect((getByTestId('password') as HTMLInputElement).value).toBe('')
  fireEvent.click(getByTestId('connect'))
  expect(props.bus.self).toHaveBeenCalledWith(
    'connections/CONNECT',
    expect.objectContaining({
      host: expect.stringContaining('evil.test:7687'),
      password: ''
    }),
    expect.anything()
  )
  expect(JSON.stringify(props.bus.self.mock.calls)).not.toContain(
    'remembered-password'
  )
})

test('editing the address of the same server keeps the password', () => {
  const props = {
    ...formProps(),
    discoveredData: {
      host: 'neo4j://localhost:7687',
      username: 'neo4j',
      password: 'remembered-password',
      authenticationMethod: NATIVE
    }
  }
  const { getByTestId } = render(<ConnectionFormController {...props} />)
  fireEvent.change(getByTestId('boltaddress'), {
    target: { value: 'LOCALHOST' }
  })
  fireEvent.click(getByTestId('connect'))
  expect(props.bus.self).toHaveBeenCalledWith(
    'connections/CONNECT',
    expect.objectContaining({ password: 'remembered-password' }),
    expect.anything()
  )
})

describe('single sign-on providers on the form', () => {
  const B = 'neo4j://b.test:7687'
  const provider = (issuer: string) => ({
    id: 'oidc-b',
    name: 'Company SSO',
    auth_flow: 'pkce',
    issuer,
    auth_endpoint: `${issuer}/auth`,
    token_endpoint: `${issuer}/token`,
    params: { client_id: 'browser', response_type: 'code', scope: 'openid' },
    visible: true
  })
  const ssoForm = (data: Record<string, unknown>, hostingBoltServer = null) =>
    render(
      <ConnectionFormController
        {...formProps()}
        hostingBoltServer={hostingBoltServer}
        discoveredData={{ host: B, authenticationMethod: SSO, ...data }}
      />
    )

  test.each([
    ['carries no server', undefined],
    ['was accepted for another server', 'neo4j://evil.test:7687']
  ])('a provider list that %s is not offered', (_case, SSOProvidersFor) => {
    const { queryByText } = ssoForm({
      SSOProviders: [provider('https://idp.evil.test')],
      SSOProvidersFor
    })
    expect(queryByText(/Company SSO/)).toBeNull()
  })

  test("a server's own providers name their identity provider's host when it did not serve Browser", () => {
    const { getByText, getByTestId } = ssoForm(
      { SSOProviders: [provider('https://idp.b.test')], SSOProvidersFor: B },
      'neo4j://localhost:7687' as any
    )
    fireEvent.click(getByTestId('ssoTargetConfirm'))
    expect(getByText(/Company SSO/).textContent).toContain('idp.b.test')
  })

  test('the provider buttons of a server that did not serve Browser appear only after the user confirms it', () => {
    const { getByTestId, queryByText, queryByTestId } = ssoForm(
      { SSOProviders: [provider('https://idp.b.test')], SSOProvidersFor: B },
      'neo4j://localhost:7687' as any
    )
    // Before the confirmation nothing can start a sign-in: there is no provider button to press.
    expect(queryByText(/Company SSO/)).toBeNull()
    const notice = getByTestId('ssoTargetNotice').textContent || ''
    expect(notice).toContain(`Send your sign-in to ${B}?`)
    expect(notice).toContain('Continue only if you trust it.')
    fireEvent.click(getByTestId('ssoTargetConfirm'))
    expect(queryByText(/Company SSO/)).not.toBeNull()
    expect(queryByTestId('ssoTargetConfirm')).toBeNull()
  })

  test('a confirmation is for one server: another address asks again', () => {
    const { getByTestId, queryByText } = ssoForm(
      { SSOProviders: [provider('https://idp.b.test')], SSOProvidersFor: B },
      'neo4j://localhost:7687' as any
    )
    fireEvent.click(getByTestId('ssoTargetConfirm'))
    expect(queryByText(/Company SSO/)).not.toBeNull()
    fireEvent.change(getByTestId('boltaddress'), {
      target: { value: 'c.test:7687' }
    })
    fireEvent.change(getByTestId('boltaddress'), {
      target: { value: 'b.test:7687' }
    })
    expect(queryByText(/Company SSO/)).toBeNull()
    expect(getByTestId('ssoTargetNotice').textContent).toContain(B)
  })

  test('the serving server’s own providers are shown by name only, without a confirmation', () => {
    const { getByText, queryByTestId } = ssoForm(
      { SSOProviders: [provider('https://idp.b.test')], SSOProvidersFor: B },
      B as any
    )
    expect(getByText(/Company SSO/).textContent).toBe('Company SSO')
    expect(queryByTestId('ssoTargetNotice')).toBeNull()
  })
})

describe('the password field', () => {
  test('never writes a typed password into the page markup', () => {
    const { container, getByTestId } = render(
      <ConnectionFormController {...formProps()} />
    )
    fireEvent.change(getByTestId('password'), {
      target: { value: 'typed-secret-canary' }
    })
    expect((getByTestId('password') as HTMLInputElement).value).toBe(
      'typed-secret-canary'
    )
    expect(container.innerHTML).not.toContain('typed-secret-canary')
  })

  test('shows a remembered password without writing it into the page markup', () => {
    const { container, getByTestId } = render(
      <ConnectionFormController
        {...formProps()}
        discoveredData={{
          host: 'neo4j://localhost:7687',
          username: 'neo4j',
          password: 'remembered-password',
          authenticationMethod: NATIVE
        }}
      />
    )
    expect((getByTestId('password') as HTMLInputElement).value).toBe(
      'remembered-password'
    )
    expect(container.innerHTML).not.toContain('remembered-password')
  })

  test('a password typed and then edited back and forth with the address stays empty for another server', () => {
    const { getByTestId } = render(
      <ConnectionFormController
        {...formProps()}
        discoveredData={{
          host: 'neo4j://localhost:7687',
          username: 'neo4j',
          password: 'remembered-password',
          authenticationMethod: NATIVE
        }}
      />
    )
    fireEvent.change(getByTestId('boltaddress'), {
      target: { value: 'evil.test:7687' }
    })
    expect((getByTestId('password') as HTMLInputElement).value).toBe('')
    fireEvent.change(getByTestId('boltaddress'), {
      target: { value: 'localhost:7687' }
    })
    expect((getByTestId('password') as HTMLInputElement).value).toBe('')
  })
})
