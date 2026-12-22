/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

/**
 * Reads a database server's discovery document and the single sign-on providers it offers to Browser.
 *
 * The exported names and the result fields (status, message, SSOProviders, otherDataDiscovered) are the
 * interface the existing discovery helpers and connect form consume; everything else is DozerDB's own.
 */
import { authLog } from 'neo4j-client-sso'

import { SSOProvider } from 'shared/modules/connections/connectionsDuck'

export const Success = 'Success'
export const FetchError = 'FetchError'
const NONE_OFFERED = 'NoProviders'

export type DiscoveryResult = {
  status: typeof Success | typeof FetchError | typeof NONE_OFFERED
  message: string
  SSOProviders: SSOProvider[]
  otherDataDiscovered: Record<string, unknown>
}

type Json = Record<string, unknown>

function asObject(value: unknown): Json | null {
  return value !== null && typeof value === 'object' && !Array.isArray(value)
    ? (value as Json)
    : null
}

/** Whether a listed provider has what Browser needs to show it: an id, a name, a flow and a client id. */
function usable(entry: unknown): entry is Json {
  const provider = asObject(entry)
  if (!provider) return false
  const clientId = asObject(provider.params)?.client_id
  return (
    ['id', 'name', 'auth_flow'].every(
      key => typeof provider[key] === 'string'
    ) && typeof clientId === 'string'
  )
}

/**
 * The single sign-on providers of a discovery document. Endpoints are optional (Browser can read them from
 * the issuer's discovery document), and a provider with an unsupported flow is kept so that choosing it
 * explains what to change rather than hiding it.
 */
export function providersFrom(document: Json): SSOProvider[] {
  const listed = asObject(document.auth_config)?.oidc_providers
  if (!Array.isArray(listed)) return []
  const providers: SSOProvider[] = []
  for (const entry of listed) {
    if (usable(entry))
      providers.push({ visible: true, ...entry } as unknown as SSOProvider)
  }
  return providers
}

/**
 * Fetches a discovery document; never rejects. A redirect is refused, not followed: the document a server answers
 * at the address Browser asked is its discovery, and an answer from anywhere else is not.
 */
export async function fetchDiscoveryDataFromUrl(
  url: string
): Promise<DiscoveryResult> {
  let document: Json | null = null
  try {
    const reply = await window.fetch(url, {
      headers: { accept: 'application/json' },
      redirect: 'error'
    })
    document =
      reply && reply.ok && !reply.redirected
        ? asObject(await reply.json())
        : null
  } catch {
    document = null
  }
  if (!document) {
    const message = `Discovery at ${url} did not answer with a JSON document.`
    authLog(message)
    return {
      status: FetchError,
      message,
      SSOProviders: [],
      otherDataDiscovered: {}
    }
  }
  const { auth_config: _offered, ...rest } = document
  const SSOProviders = providersFrom(document)
  const ids = SSOProviders.map(provider => provider.id)
  authLog(
    ids.length > 0
      ? `Discovery at ${url} offers single sign-on providers ${ids.join(', ')}.`
      : `Discovery at ${url} offers no single sign-on provider.`
  )
  return {
    status: ids.length > 0 ? Success : NONE_OFFERED,
    message:
      ids.length > 0
        ? 'Single sign-on providers found.'
        : 'No single sign-on provider offered.',
    SSOProviders,
    otherDataDiscovered: rest
  }
}
