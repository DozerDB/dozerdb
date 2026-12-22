/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
// The one wait limit of the packaged checks, for the JavaScript probes: the same variable and rules as
// scripts/wait_limit.py (default 120 s; DOZERDB_WAIT_LIMIT_SECONDS raises it, as a plain decimal number never
// below the default; a request gets half of it).

export const VARIABLE = 'DOZERDB_WAIT_LIMIT_SECONDS';
export const DEFAULT = 120;
// A plain decimal number, as wait_limit.py accepts it: digits with an optional fraction, no sign, exponent,
// underscore or other base.
const DECIMAL = /^\s*\d+(?:\.\d+)?\s*$/;

/** The limit of a polling wait in seconds, never less than atLeast. */
export function waitLimitSeconds(atLeast = 0) {
  const text = process.env[VARIABLE];
  let value = DEFAULT;
  if (text !== undefined) {
    value = DECIMAL.test(text) ? Number(text) : NaN;
    if (!(value >= DEFAULT)) {
      throw new Error(`${VARIABLE} must be a number of seconds of at least ${DEFAULT}, found '${text}'`);
    }
  }
  return Math.max(value, atLeast);
}

/** The limit of one request, connection or handshake inside a wait: half the wait limit, never less than atLeast. */
export function requestLimitSeconds(atLeast = 0) {
  return Math.max(waitLimitSeconds() / 2, atLeast);
}
