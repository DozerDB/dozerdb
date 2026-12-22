/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

// Removes @import rules that load a style sheet from another host, such as the web fonts that @neo4j-ndl/base takes
// from Google. DozerDB Browser contacts no host but the server that delivers it; the fonts it needs are bundled.
const REMOTE_IMPORT =
  /@import\s*(?:url\(\s*)?(?:"(?:https?:)?\/\/[^"]*"|'(?:https?:)?\/\/[^']*'|(?:https?:)?\/\/[^)\s]*)\s*\)?[^;]*;/gi

module.exports = source => source.replace(REMOTE_IMPORT, '')
