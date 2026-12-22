/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
import fs from 'fs'
import path from 'path'

import { removeRetiredKeys, setStorage } from 'services/localstorage'

// eslint-disable-next-line @typescript-eslint/no-var-requires
const stripRemoteImports = require('../../build_scripts/strip-remote-imports-loader')

const ROOT = path.resolve(__dirname, '../..')
// Names of reporting services and of the hosts Neo4j Browser sends to.
const REPORTING =
  /@sentry|sentry\.io|segment\.(com|io)|canny\.io\/sdk|SEGMENT_KEY|mixpanel|amplitude|posthog|google-analytics/i

const sources = (dir: string): string[] =>
  fs.readdirSync(dir, { withFileTypes: true }).flatMap(entry => {
    const file = path.join(dir, entry.name)
    if (entry.isDirectory()) return sources(file)
    return /\.(ts|tsx|js|html|css|less)$/.test(entry.name) ? [file] : []
  })

describe('DozerDB Browser reports nothing', () => {
  test('no source, build script or dependency names a reporting service', () => {
    const files = [
      path.join(ROOT, 'package.json'),
      path.join(ROOT, 'yarn.lock'),
      ...sources(path.join(ROOT, 'build_scripts')),
      ...sources(path.join(ROOT, 'src')).filter(file => file !== __filename)
    ]
    expect(files.length).toBeGreaterThan(100)
    expect(
      files.filter(file => REPORTING.test(fs.readFileSync(file, 'utf8')))
    ).toEqual([])
  })

  test('style sheets of other hosts are dropped at build time, local ones kept', () => {
    expect(
      stripRemoteImports(
        "@import url('https://fonts.googleapis.com/css2?a=300;400&b=c');" +
          "@import url(//cdn.example/a.css) screen;@import'//cdn.example/b.css';" +
          "@import './local.css';a{}"
      )
    ).toBe("@import './local.css';a{}")
  })

  test('the tracking id an earlier version stored is removed', () => {
    const removeItem = jest.fn()
    setStorage({ removeItem } as unknown as Storage)
    removeRetiredKeys()
    setStorage(window.localStorage)
    expect(removeItem).toHaveBeenCalledWith('neo4j.udc')
  })
})
