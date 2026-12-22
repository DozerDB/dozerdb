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
import ts from 'typescript'

// The single sign-on callback must leave the address bar before any module that injects style sheets evaluates
// (such a sheet keeps the address it was created at as the Referer of the fonts it loads later). These checks pin
// the two conditions that guarantee it: the entry point imports ./ssoCallback first, and the modules that
// ./ssoCallback itself loads, followed as the build emits them (type-only imports dropped), inject no styles.
const SRC = path.resolve(__dirname, '..')
// The path aliases of tsconfig.json (the webpack aliases mirror them): `name/*` maps a prefix, any other key one
// exact specifier. Targets are relative to its baseUrl.
const TSCONFIG = path.resolve(SRC, '../tsconfig.json')
const { compilerOptions } = ts.readConfigFile(TSCONFIG, ts.sys.readFile).config
const BASE = path.resolve(path.dirname(TSCONFIG), compilerOptions.baseUrl)
const ALIASES: [string, string][] = Object.entries(
  compilerOptions.paths as Record<string, string[]>
).map(([alias, [target]]) => [alias.replace(/\*$/, ''), target.replace(/\*$/, '')])
// Packages ./ssoCallback may load: none of them injects style sheets.
const ALLOWED_PACKAGES = ['neo4j-client-sso']

function resolveLocal(from: string, specifier: string): string | null {
  const bases = specifier.startsWith('.')
    ? [path.resolve(path.dirname(from), specifier)]
    : [
        ...ALIASES.filter(([alias]) =>
          alias.endsWith('/') ? specifier.startsWith(alias) : specifier === alias
        ).map(([alias, target]) =>
          path.join(BASE, target + specifier.slice(alias.length))
        ),
        path.join(SRC, specifier),
        path.join(SRC, 'shared', specifier)
      ]
  for (const base of bases)
    for (const candidate of [
      base,
      ...['.ts', '.tsx', '.js', '/index.ts', '/index.tsx', '/index.js'].map(
        ext => base + ext
      )
    ])
      if (fs.existsSync(candidate) && fs.statSync(candidate).isFile())
        return candidate
  return null
}

/** The modules a source loads at run time, in order: its imports as the build emits them, without type-only ones. */
function runtimeImports(file: string, source = fs.readFileSync(file, 'utf8')): string[] {
  const { outputText } = ts.transpileModule(source, {
    compilerOptions: {
      module: ts.ModuleKind.CommonJS,
      jsx: ts.JsxEmit.React,
      esModuleInterop: true
    },
    fileName: file
  })
  const found: string[] = []
  const pattern = /require\("([^"]+)"\)/g
  for (
    let match = pattern.exec(outputText);
    match;
    match = pattern.exec(outputText)
  )
    found.push(match[1])
  return found
}

function importChain(entry: string) {
  const files = new Set<string>()
  const packages = new Set<string>()
  const pending = [entry]
  while (pending.length) {
    const file = pending.pop() as string
    if (files.has(file)) continue
    files.add(file)
    for (const specifier of runtimeImports(file)) {
      const local = resolveLocal(file, specifier)
      if (local) pending.push(local)
      else
        packages.add(
          specifier.startsWith('@')
            ? specifier.split('/').slice(0, 2).join('/')
            : specifier.split('/')[0]
        )
    }
  }
  return { files: [...files], packages: [...packages] }
}

/** The first module a source loads, as the build emits its imports (any quoting, import-equals or re-export). */
function firstImport(source: string): string | undefined {
  return runtimeImports(path.join(SRC, 'browser/entry.tsx'), source)[0]
}

test.each([
  ['a double-quoted import', 'import "./styles"\nimport \'./ssoCallback\'\n'],
  // Used, so that the build keeps it (an unused import-equals is elided and loads nothing).
  ['an import-equals require', "import x = require('./styles')\nimport './ssoCallback'\nx()\n"],
  ['a re-export', "export * from './styles'\nimport './ssoCallback'\n"]
])('the first-import guard sees %s written first', (_case, source) => {
  expect(firstImport(source)).toBe('./styles')
})

test('the entry point imports the callback capture before anything else', () => {
  const entry = fs.readFileSync(path.join(SRC, 'browser/index.tsx'), 'utf8')
  expect(firstImport(entry)).toBe('./ssoCallback')
})

test('the callback capture loads no module that injects style sheets', () => {
  const { files, packages } = importChain(
    path.join(SRC, 'browser/ssoCallback.ts')
  )
  expect(files.map(file => path.relative(SRC, file)).sort()).toEqual([
    'browser/ssoCallback.ts',
    'shared/modules/app/appDuck.ts',
    'shared/services/boltscheme.utils.ts',
    'shared/services/sso/pkceFlow.ts',
    'shared/services/sso/ssoSession.ts'
  ])
  expect(packages.sort()).toEqual(ALLOWED_PACKAGES)
  for (const file of files) {
    const text = fs.readFileSync(file, 'utf8')
    expect(text).not.toMatch(
      /\.css['"]|styled-components|createGlobalStyle|insertRule|createElement\(\s*['"]style/
    )
  }
})
