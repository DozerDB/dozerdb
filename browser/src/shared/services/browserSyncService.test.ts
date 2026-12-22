/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
import { initialize } from './browserSyncService'

// Browser Sync signs in with Firebase Auth and keeps its data in the Realtime
// Database. Both services must be registered on the app Browser creates.
// No network: the app is created but neither service is called.
describe('Browser Sync initialization', () => {
  const config = {
    apiKey: 'test-api-key',
    authDomain: 'browser-sync-test.firebaseapp.com',
    databaseURL: 'https://browser-sync-test.firebaseio.com'
  }

  test('creates the default app with the auth and database services', () => {
    const app: any = initialize(config)

    expect(app.name).toBe('[DEFAULT]')
    expect(app.options.databaseURL).toBe(config.databaseURL)
    expect(typeof app.auth).toBe('function')
    expect(typeof app.database).toBe('function')
  })

  test('creates the app only once', () => {
    expect(initialize(config)).toBeUndefined()
  })
})
