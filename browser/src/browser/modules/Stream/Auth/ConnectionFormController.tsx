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
import { debounce } from 'lodash-es'
import { authLog } from 'neo4j-client-sso'
import React, { Component } from 'react'
import { connect } from 'react-redux'
import { withBus } from 'react-suber'

import ChangePasswordForm from './ChangePasswordForm'
import ConnectForm from './ConnectForm'
import ConnectedView from './ConnectedView'
import { StyledConnectionBody } from './styled'
import { NATIVE, NO_AUTH, SSO } from 'services/bolt/boltHelpers'
import { Success } from 'shared/services/sso/ssoDiscovery'
import {
  generateBoltUrl,
  getScheme,
  isNonSupportedRoutingSchemeError,
  toggleSchemeRouting
} from 'services/boltscheme.utils'
import {
  getAllowedBoltSchemes,
  getHostingBoltServer
} from 'shared/modules/app/appDuck'
import { CLOUD_SCHEMES } from 'shared/modules/app/appDuck'
import { executeSystemCommand } from 'shared/modules/commands/commandsDuck'
import {
  CONNECT,
  VERIFY_CREDENTIALS,
  connectedByUser,
  getActiveConnection,
  getActiveConnectionData,
  getConnectionData,
  isConnected,
  rememberedConnection,
  setActiveConnection,
  updateConnection
} from 'shared/modules/connections/connectionsDuck'
import {
  AuthenticationMethod,
  FORCE_CHANGE_PASSWORD
} from 'shared/modules/connections/connectionsDuck'
import { shouldRetainConnectionCredentials } from 'shared/modules/dbMeta/dbMetaDuck'
import { CONNECTION_ID } from 'shared/modules/discovery/discoveryDuck'
import { fetchBrowserDiscoveryDataFromUrl } from 'shared/modules/discovery/discoveryHelpers'
import { FOCUS } from 'shared/modules/editor/editorDuck'
import {
  getInitCmd,
  getPlayImplicitInitCommands
} from 'shared/modules/settings/settingsDuck'
import { NEO4J_CLOUD_DOMAINS } from 'shared/modules/settings/settingsDuck'
import { boltToHttp } from 'shared/services/boltscheme.utils'
import { isCloudHost } from 'shared/services/utils'
import { isHostingServer } from 'shared/services/sso/pkceFlow'
import { sameCredentialServer } from 'shared/services/sso/ssoSession'
import {
  providersFor,
  vouchedProviders
} from 'shared/services/sso/providerOrigin'
import { Neo4jError } from 'neo4j-driver'
import { GlobalState } from 'shared/globalState'

// byUser: whether the user asked for this connection (only then does its server become the remembered one).
type ConnectOptions = { byUser?: boolean }

const isAuraHost = (host: string) => isCloudHost(host, NEO4J_CLOUD_DOMAINS)

function getAllowedAuthMethodsForHost(host: string): AuthenticationMethod[] {
  return isAuraHost(host) ? [NATIVE, SSO] : [NATIVE, SSO, NO_AUTH]
}

const getAllowedSchemesForHost = (host: string, allowedSchemes: string[]) =>
  isAuraHost(host) ? CLOUD_SCHEMES : allowedSchemes

export class ConnectionFormController extends Component<any, any> {
  constructor(props: any) {
    super(props)
    const connection = this.getConnection()

    const { searchParams } = new URL(window.location.href)
    const searchParamAuthMethod = searchParams.get('preselectAuthMethod')
    const authenticationMethod =
      searchParamAuthMethod ??
      ((connection && connection.authenticationMethod) || NATIVE)

    const allowedSchemes = getAllowedSchemesForHost(
      connection.host,
      props.allowedSchemes
    )

    this.state = {
      requestedUseDb: '',
      ...connection,
      host: generateBoltUrl(allowedSchemes, connection.host),
      authenticationMethod,
      isLoading: false,
      connecting: false,
      passwordChangeNeeded: props.passwordChangeNeeded || false,
      forcePasswordChange: props.forcePasswordChange || false,
      successCallback: props.onSuccess || (() => {}),
      used: props.isConnected
    }
  }

  componentDidMount(): void {
    const { authenticationMethod, host } = this.state
    // The form connects on its own only to the server that served Browser or the one remembered; a server named
    // only by a link waits for the user's click on connect, with its address shown.
    if (
      authenticationMethod === NO_AUTH &&
      (isHostingServer(this.props.hostingBoltServer, host) ||
        sameCredentialServer(this.rememberedHost(), host))
    ) {
      this.connectAutomatically(() => this.setState({ connecting: false }))
      this.setState({ connecting: true })
    }
  }

  // The server local storage remembers: the one before a pending link's, or the connection's own.
  rememberedHost(): string | null {
    return rememberedConnection(this.getConnection())?.host ?? null
  }

  // Not the user's action: the server it reaches is not remembered in place of an earlier one.
  connectAutomatically = (doneFn: () => void) => {
    this.connect(doneFn, null, false, { byUser: false })
  }

  getConnection() {
    return this.props.discoveredData || this.props.frame.connectionData || {}
  }

  tryConnect = (password: any, doneFn: any) => {
    this.props.error({})
    this.props.bus.self(
      VERIFY_CREDENTIALS,
      { ...this.state, password },
      (res: any) => doneFn(res)
    )
  }

  connect = (
    doneFn = () => {},
    onError: any = null,
    noResetConnectionOnFail = false,
    { byUser = true }: ConnectOptions = {}
  ) => {
    this.props.error({})
    this.props.bus.self(
      CONNECT,
      {
        ...this.state,
        noResetConnectionOnFail
      },
      (res: any) => {
        if (res.success) {
          doneFn()
          this.saveAndStart({ byUser })
        } else {
          if (
            res.error.code === 'Neo.ClientError.Security.CredentialsExpired'
          ) {
            doneFn()
            this.setState({ passwordChangeNeeded: true })
          } else if (
            !isAuraHost(this.state.host) &&
            isNonSupportedRoutingSchemeError(res.error)
          ) {
            // Need to switch scheme to bolt:// for Neo4j 3.x connections
            const url = toggleSchemeRouting(this.state.host)
            this.props.error(
              Error(
                `Could not connect with the "${getScheme(
                  this.state.host
                )}://" scheme to this Neo4j server. Automatic retry using the "${getScheme(
                  url
                )}://" scheme in a moment...`
              )
            )
            this.setState({ host: url, hostInputVal: url }, () => {
              setTimeout(() => {
                this.connect(doneFn, onError, noResetConnectionOnFail, {
                  byUser
                })
              }, 5000)
            })
            return
          } else {
            doneFn()
            if (onError) {
              return onError(res)
            }
            this.props.error(res.error)
          }
        }
      }
    )
  }

  onDatebaseChange = (event: any) => {
    const requestedUseDb = event.target.value
    this.setState({ requestedUseDb })
    this.props.error({})
  }

  onUsernameChange = (event: any) => {
    const username = event.target.value
    this.setState({ username })
    this.props.error({})
  }

  onPasswordChange = (event: any) => {
    const password = event.target.value
    this.setState({ password })
    this.props.error({})
  }

  onSSOProviderClicked = () => {
    this.props.updateConnection({
      authenticationMethod: this.state.authenticationMethod
    })
  }

  onAuthenticationMethodChange(event: any) {
    const authenticationMethod = event.target.value
    const username =
      authenticationMethod === NO_AUTH ? '' : this.state.username || 'neo4j'
    const password = authenticationMethod === NO_AUTH ? '' : this.state.password
    this.setState({ authenticationMethod, username, password })
    if (authenticationMethod === SSO) {
      this.fetchHostDiscovery(this.state.host)
    }
    this.props.error({})
  }

  fetchHostDiscovery = debounce((host: string) => {
    const connection = this.getConnection()
    if (!sameCredentialServer(connection.host, host)) {
      this.setState({ SSOLoading: true })
      // The address's own discovery, answered by that server: its providers are accepted for that address.
      const discoveryUrl = boltToHttp(host)
      fetchBrowserDiscoveryDataFromUrl(discoveryUrl).then(result => {
        if (result.status === Success) {
          this.setState({
            ...vouchedProviders(discoveryUrl, host, result.SSOProviders),
            SSOError: undefined,
            SSOLoading: false
          })
        } else {
          const message = `Failed to load SSO providers ${result.message}`
          authLog(message)
          this.setState({
            SSOError: message,
            SSOLoading: false
          })
        }
      })
    } else {
      const { SSOProviders, SSOProvidersFor, SSOError } = connection
      this.setState({
        SSOProviders,
        SSOProvidersFor,
        SSOError,
        SSOLoading: false
      })
    }
  }, 200)

  onHostChange(fallbackScheme: any, val: any) {
    const allowedSchemes = getAllowedSchemesForHost(
      val,
      this.props.allowedSchemes
    )
    const url = generateBoltUrl(allowedSchemes, val, fallbackScheme)
    // A password belongs to the server it was entered for: another server's address empties it.
    const keepPassword = sameCredentialServer(this.state.host, url)
    this.setState({
      host: url,
      hostInputVal: url,
      ...(!keepPassword && { password: '' })
    })
    if (this.state.authenticationMethod === SSO) {
      this.fetchHostDiscovery(url)
    }
    this.props.error({})
  }

  onChangePasswordChange(): void {
    this.props.error({})
  }

  onChangePassword({
    newPassword,
    error
  }: {
    newPassword: string
    error?: Neo4jError
  }): void {
    this.setState({ isLoading: true })
    if (error && error.code) {
      this.setState({ isLoading: false })
      return this.props.error(error)
    }
    if (this.state.password === null) {
      this.setState({ isLoading: false })
      return this.props.error({ message: 'Please set existing password' })
    }
    this.props.error({})
    this.props.bus.self(
      FORCE_CHANGE_PASSWORD,
      {
        host: this.state.host,
        username: this.state.username,
        password: this.state.password,
        newPassword
      },
      (response: any) => {
        if (response.success) {
          return this.setState({ password: newPassword }, () => {
            let retries = 5
            const retryFn = (res: any) => {
              // New password not accepted yet, initiate retry
              if (res.error.code === 'Neo.ClientError.Security.Unauthorized') {
                retries--
                if (retries > 0) {
                  setTimeout(
                    () =>
                      this.connect(
                        () => {
                          this.setState({ isLoading: false })
                        },
                        retryFn,
                        true
                      ),
                    200
                  )
                }
              } else {
                this.props.error(res.error)
              }
            }
            this.connect(
              () => {
                this.setState({ isLoading: false })
              },
              retryFn,
              true
            )
          })
        }
        this.setState({ isLoading: false })
        this.props.error(response.error)
      }
    )
  }

  saveAndStart({ byUser = true }: ConnectOptions = {}): void {
    this.setState({ forcePasswordChange: false, used: true })
    this.state.successCallback()
    this.props.bus && this.props.bus.send(FOCUS)
    this.saveCredentials({ byUser })
    this.props.setActiveConnection(CONNECTION_ID)

    if (this.props.playImplicitInitCommands) {
      this.props.executeInitCmd()
    }
    //We don't know if credentials should be stored yet
    // so we remove them from the form
    this.setState({ username: '', password: '' })
  }

  saveCredentials({ byUser = true }: ConnectOptions = {}): void {
    const connection = {
      id: CONNECTION_ID,
      host: this.state.host,
      username: this.state.username,
      password: this.state.password,
      authenticationMethod: this.state.authenticationMethod
    }
    // Only the user's own connect makes a server named by a link the remembered one.
    if (byUser) this.props.connectedByUser(connection)
    else this.props.updateConnection(connection)
  }

  render() {
    let view
    if (
      this.state.forcePasswordChange ||
      (!this.props.isConnected && this.state.passwordChangeNeeded)
    ) {
      view = (
        <ChangePasswordForm
          showExistingPasswordInput={this.props.showExistingPasswordInput}
          onChangePasswordClick={this.onChangePassword.bind(this)}
          onChange={this.onChangePasswordChange.bind(this)}
          tryConnect={(password: any, doneFn: any) => {
            this.setState({ isLoading: true }, () =>
              this.tryConnect(password, doneFn)
            )
          }}
          isLoading={this.state.isLoading}
        >
          {this.props.children}
        </ChangePasswordForm>
      )
    } else if (
      this.props.isConnected &&
      this.props.activeConnectionData &&
      this.props.activeConnectionData.authEnabled !== false // falsy value indicates (except false) we don't know yet, so see that as enabled.
    ) {
      view = (
        <ConnectedView
          host={this.state.host}
          username={this.props.activeConnectionData.username}
          storeCredentials={this.props.storeCredentials}
          hideStoreCredentials={this.state.authenticationMethod === NO_AUTH}
        />
      )
    } else if (
      this.props.isConnected &&
      this.props.activeConnectionData &&
      this.props.activeConnectionData.authEnabled === false // explicit false = auth disabled for sure
    ) {
      view = (
        <StyledConnectionBody>
          You have a working connection and server auth is disabled.
        </StyledConnectionBody>
      )
    } else if (!this.props.isConnected && !this.state.passwordChangeNeeded) {
      const host = this.state.hostInputVal || this.state.host
      const allowedSchemes = getAllowedSchemesForHost(
        host,
        this.props.allowedSchemes
      )
      view = (
        <ConnectForm
          onConnectClick={this.connect.bind(this)}
          onHostChange={this.onHostChange.bind(this)}
          onUsernameChange={this.onUsernameChange}
          onPasswordChange={this.onPasswordChange}
          onDatabaseChange={this.onDatebaseChange}
          onAuthenticationMethodChange={this.onAuthenticationMethodChange.bind(
            this
          )}
          connecting={this.state.connecting}
          setIsConnecting={(connecting: boolean) =>
            this.setState({ connecting })
          }
          host={host}
          hostServedThisBrowser={isHostingServer(
            this.props.hostingBoltServer,
            host
          )}
          SSOError={this.state.SSOError}
          SSOProviders={providersFor(host, this.state)}
          SSOLoading={this.state.SSOLoading}
          username={this.state.username}
          password={this.state.password}
          database={this.state.requestedUseDb}
          supportsMultiDb={this.state.supportsMultiDb}
          used={this.state.used}
          allowedSchemes={allowedSchemes}
          allowedAuthMethods={getAllowedAuthMethodsForHost(
            this.state.hostInputVal || this.state.host
          )}
          authenticationMethod={this.state.authenticationMethod}
          onSSOProviderClicked={this.onSSOProviderClicked}
        />
      )
    }
    return view
  }
}

const mapStateToProps = (state: GlobalState) => {
  return {
    discoveredData: getConnectionData(state, CONNECTION_ID),
    initCmd: getInitCmd(state),
    activeConnection: getActiveConnection(state),
    activeConnectionData: getActiveConnectionData(state),
    playImplicitInitCommands: getPlayImplicitInitCommands(state),
    storeCredentials: shouldRetainConnectionCredentials(state),
    isConnected: isConnected(state),
    allowedSchemes: getAllowedBoltSchemes(state),
    hostingBoltServer: getHostingBoltServer(state)
  }
}

const mapDispatchToProps = (dispatch: any) => {
  return {
    updateConnection: (connection: any) => {
      dispatch(updateConnection(connection))
    },
    connectedByUser: (connection: any) => {
      dispatch(connectedByUser(connection))
    },
    setActiveConnection: (id: string) => dispatch(setActiveConnection(id)),
    dispatchInitCmd: (initCmd: any) => dispatch(executeSystemCommand(initCmd))
  }
}

const mergeProps = (stateProps: any, dispatchProps: any, ownProps: any) => {
  return {
    playImplicitInitCommands: stateProps.playImplicitInitCommands,
    activeConnection: stateProps.activeConnection,
    activeConnectionData: stateProps.activeConnectionData,
    storeCredentials: stateProps.storeCredentials,
    isConnected: stateProps.isConnected,
    allowedSchemes: stateProps.allowedSchemes,
    hostingBoltServer: stateProps.hostingBoltServer,
    discoveredData: stateProps.discoveredData,
    ...ownProps,
    ...dispatchProps,
    executeInitCmd: () => {
      dispatchProps.dispatchInitCmd(stateProps.initCmd)
    }
  }
}

export default withBus(
  connect(
    mapStateToProps,
    mapDispatchToProps,
    mergeProps
  )(ConnectionFormController)
)
