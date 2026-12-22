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
import { setEditorTheme } from 'neo4j-arc/cypher-language-support'
import React, { useEffect } from 'react'
import { connect } from 'react-redux'
import { withBus } from 'react-suber'
import { ThemeProvider } from 'styled-components'

import asTitleString from '../DocTitle/titleStringBuilder'
import FeatureToggleProvider from '../FeatureToggle/FeatureToggleProvider'
import Main from '../Main/Main'
import Sidebar from '../Sidebar/Sidebar'
import BrowserSyncInit from '../Sync/BrowserSyncInit'
import UserInteraction from '../UserInteraction'
import PerformanceOverlay from './PerformanceOverlay'
import { useKeyboardShortcuts } from './keyboardShortcuts'
import {
  StyledApp,
  StyledBody,
  StyledMainWrapper,
  StyledWrapper
} from './styled'
import ErrorBoundary from 'browser-components/ErrorBoundary'
import FileDrop from 'browser-components/FileDrop/FileDrop'
import DesktopApi from 'browser-components/desktop-api/desktop-api'
import {
  buildConnectionCreds,
  getDesktopTheme
} from 'browser-components/desktop-api/desktop-api.handlers'
import useDerivedTheme from 'browser-hooks/useDerivedTheme'
import * as themes from 'browser/styles/themes'
import { GlobalState } from 'shared/globalState'
import { URL_ARGUMENTS_CHANGE, inWebEnv } from 'shared/modules/app/appDuck'
import { getErrorMessage } from 'shared/modules/commands/commandsDuck'
import {
  INITIAL_SWITCH_CONNECTION_FAILED,
  SILENT_DISCONNECT,
  SWITCH_CONNECTION,
  SWITCH_CONNECTION_FAILED,
  getActiveConnection,
  getActiveConnectionData,
  getConnectionData,
  getConnectionState,
  getLastConnectionUpdate,
  getUseDb,
  isConnected
} from 'shared/modules/connections/connectionsDuck'
import {
  findDatabaseByNameOrAlias,
  getTrialStatus,
  shouldAllowOutgoingConnections
} from 'shared/modules/dbMeta/dbMetaDuck'
import {
  CONNECTION_ID,
  INJECTED_DISCOVERY
} from 'shared/modules/discovery/discoveryDuck'
import { getExperimentalFeatures } from 'shared/modules/experimentalFeatures/experimentalFeaturesDuck'
import { utilizeBrowserSync } from 'shared/modules/features/featuresDuck'
import {
  LIGHT_THEME,
  codeFontLigatures,
  getBrowserSyncConfig,
  getTheme
} from 'shared/modules/settings/settingsDuck'
import { getOpenDrawer } from 'shared/modules/sidebar/sidebarDuck'
import { toggle } from 'shared/modules/sidebar/sidebarDuck'
import { getMetadata, getUserAuthStatus } from 'shared/modules/sync/syncDuck'

export const MAIN_WRAPPER_DOM_ID = 'MAIN_WRAPPER_DOM_ID'

export function App(props: any) {
  const [derivedTheme, setEnvironmentTheme] = useDerivedTheme(
    props.theme,
    LIGHT_THEME
  )
  // @ts-expect-error ts-migrate(7053) FIXME: No index signature with a parameter of type 'strin... Remove this comment to see the full error message
  const themeData = themes[derivedTheme] || themes[LIGHT_THEME]

  // update cypher editor theme
  useEffect(() => {
    setEditorTheme(derivedTheme)
  }, [derivedTheme])

  useKeyboardShortcuts(props.bus)

  const {
    browserSyncAuthStatus,
    browserSyncConfig,
    browserSyncMetadata,
    bus,
    codeFontLigatures,
    connectionState,
    isDatabaseUnavailable,
    defaultConnectionData,
    drawer,
    errorMessage,
    experimentalFeatures,
    handleNavClick,
    lastConnectionUpdate,
    loadExternalScripts,
    loadSync,
    store,
    syncConsent,
    titleString,
    useDb
  } = props

  useEffect(() => {
    document.title = titleString
  }, [titleString])

  const wrapperClassNames = codeFontLigatures ? '' : 'disable-font-ligatures'
  return (
    <ErrorBoundary>
      <DesktopApi
        onMount={(...args: any[]) => {
          buildConnectionCreds(...args, { defaultConnectionData })
            .then(creds => bus.send(INJECTED_DISCOVERY, creds))
            .catch(() => bus.send(INITIAL_SWITCH_CONNECTION_FAILED))

          getDesktopTheme(...args)
            .then(theme => setEnvironmentTheme(theme))
            .catch(setEnvironmentTheme(null))
        }}
        onGraphActive={(...args: any[]) => {
          buildConnectionCreds(...args, { defaultConnectionData })
            .then(creds => bus.send(SWITCH_CONNECTION, creds))
            .catch(() => bus.send(SWITCH_CONNECTION_FAILED))
        }}
        onGraphInactive={() => bus.send(SILENT_DISCONNECT)}
        onColorSchemeUpdated={(...args: any[]) =>
          getDesktopTheme(...args)
            .then(theme => setEnvironmentTheme(theme))
            .catch(setEnvironmentTheme(null))
        }
        onArgumentsChange={(argsString: any) => {
          bus.send(URL_ARGUMENTS_CHANGE, { url: `?${argsString}` })
        }}
      />
      <PerformanceOverlay />
      <ThemeProvider theme={themeData}>
        <FeatureToggleProvider features={experimentalFeatures}>
          <FileDrop store={store}>
            <StyledWrapper className={wrapperClassNames}>
              <UserInteraction />
              {syncConsent && loadExternalScripts && loadSync && (
                <BrowserSyncInit
                  authStatus={browserSyncAuthStatus}
                  authData={browserSyncMetadata}
                  config={browserSyncConfig}
                />
              )}
              <StyledApp>
                <StyledBody>
                  <ErrorBoundary>
                    <Sidebar
                      selectedDrawerName={drawer}
                      onNavClick={handleNavClick}
                    />
                  </ErrorBoundary>
                  <StyledMainWrapper id={MAIN_WRAPPER_DOM_ID}>
                    <Main
                      connectionState={connectionState}
                      lastConnectionUpdate={lastConnectionUpdate}
                      errorMessage={errorMessage}
                      useDb={useDb}
                      isDatabaseUnavailable={isDatabaseUnavailable}
                      trialStatus={props.trialStatus}
                    />
                  </StyledMainWrapper>
                </StyledBody>
              </StyledApp>
            </StyledWrapper>
          </FileDrop>
        </FeatureToggleProvider>
      </ThemeProvider>
    </ErrorBoundary>
  )
}

const mapStateToProps = (state: GlobalState) => {
  const useDb = getUseDb(state)
  const isDatabaseUnavailable =
    useDb === null ||
    findDatabaseByNameOrAlias(state, useDb)?.status !== 'online'

  const connectionData = getActiveConnectionData(state)
  return {
    experimentalFeatures: getExperimentalFeatures(state),
    drawer: getOpenDrawer(state),
    activeConnection: getActiveConnection(state),
    theme: getTheme(state),
    codeFontLigatures: codeFontLigatures(state),
    connectionState: getConnectionState(state),
    lastConnectionUpdate: getLastConnectionUpdate(state),
    errorMessage: getErrorMessage(state),
    loadExternalScripts:
      shouldAllowOutgoingConnections(state) !== false && isConnected(state),
    titleString: asTitleString(connectionData),
    defaultConnectionData: getConnectionData(state, CONNECTION_ID),
    syncConsent: state.syncConsent.consented,
    browserSyncMetadata: getMetadata(state),
    browserSyncConfig: getBrowserSyncConfig(state),
    browserSyncAuthStatus: getUserAuthStatus(state),
    loadSync: utilizeBrowserSync(state),
    isWebEnv: inWebEnv(state),
    useDb,
    isDatabaseUnavailable,
    trialStatus: getTrialStatus(state)
  }
}

const mapDispatchToProps = (dispatch: any) => {
  return {
    handleNavClick: (id: any) => {
      dispatch(toggle(id))
    }
  }
}

export default withBus(connect(mapStateToProps, mapDispatchToProps)(App))
