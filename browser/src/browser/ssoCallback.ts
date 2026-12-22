/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

/*
 * Imported first by the entry point, before any other module runs: a single sign-on callback's parameters are
 * kept in memory and removed from the address bar and the tab's history entry before other modules evaluate.
 * Style sheets that modules inject while they evaluate keep the address they were created at as the Referer of
 * the fonts they load later, so an authorization response still in the address would travel on with those
 * requests.
 *
 * Constraints (ssoCallback.test.ts checks (a) and the first-import position):
 * (a) The modules this file loads run before it (pkceFlow, ssoSession, boltscheme.utils, appDuck and the package
 *     neo4j-client-sso). None of them may load a module that injects style sheets; keep type-only imports as
 *     `import type`. The test follows local modules only and trusts neo4j-client-sso: on each upgrade of that
 *     package, recheck its own dependencies (today file-saver, jwt-decode and lodash.pick, none of which touches
 *     the document's styles).
 * (b) It runs before the core-js and regenerator-runtime polyfills that ./init loads, so the code it loads must
 *     not need them.
 * (c) The `importOrder` setting in .prettierrc would move this import below react and react-dom if its sort plugin
 *     were installed (it is not today); keep it first by hand.
 */
import { captureSsoCallback } from 'shared/services/sso/pkceFlow'

captureSsoCallback()
