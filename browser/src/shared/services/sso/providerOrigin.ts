/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
import type { SSOProvider } from 'shared/modules/connections/connectionsDuck'
import { boltServer, encryptedBolt, sameCredentialServer } from './ssoSession'

/*
 * Provider origin. The single sign-on providers Browser offers or stores for a Bolt server are only those that
 * server's own discovery document listed: the document the server answers at the root (`/`, no query) of its own
 * host, fetched by Browser without following a redirect, or, for the server that served this Browser page, that
 * page's discovery endpoint. Discovery fetched from anywhere else (another path or a query on the same host, a
 * redirect, a link's discovery URL, a third party's host) can name a target address but its providers are dropped.
 *
 * Every provider list Browser keeps carries the Bolt server it was accepted for (`SSOProvidersFor`). Each place
 * that merges, stores, restores or shows providers asks this module whether the list belongs to the connection's
 * server; nothing else decides or tags a list.
 */

/** Providers and the Bolt server whose own discovery listed them. */
export type ProviderList = {
  SSOProviders?: SSOProvider[]
  SSOProvidersFor?: string
  // Fetched from the server's own address (its Bolt host and port): such a list wins a provider id collision
  // (the serving server's own list replaces the merged one anyway). Never stored.
  ownAddress?: boolean
}

/** What the serving server's own discovery endpoint advertises: its Bolt address and its own providers. */
export type HostingDiscovery = ProviderList & { host: string }

const NONE: SSOProvider[] = []

/**
 * The origin of a URL that can be a server's discovery document: http or https, at the root path `/` with no
 * query, fragment or user information (a server answers discovery at its root on its HTTP, HTTPS and Bolt ports;
 * anything else on its host, such as an upload or a page, is not its discovery). Null for any other URL.
 */
function discoveryDocumentOrigin(
  url: unknown
): { host: string; port: string; secure: boolean } | null {
  if (typeof url !== 'string') return null
  try {
    const parsed = new URL(url)
    if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') return null
    if (parsed.pathname !== '/' || parsed.search || parsed.hash) return null
    if (parsed.username || parsed.password) return null
    // The written form must be the root as well: a path that normalises to `/` (dot segments) is not.
    const written = url
      .trim()
      .replace(/^[A-Za-z][A-Za-z0-9+.-]*:\/\/[^/?#]*/, '')
    if (written !== '' && written !== '/') return null
    return {
      host: parsed.hostname.toLowerCase(),
      port: parsed.port || (parsed.protocol === 'https:' ? '443' : '80'),
      secure: parsed.protocol === 'https:'
    }
  } catch {
    return null
  }
}

/** Whether a discovery URL (as a link's `discoveryURL` names it) can be a server's discovery document at all. */
export function isDiscoveryDocumentUrl(url: unknown): boolean {
  return discoveryDocumentOrigin(url) !== null
}

/**
 * Whether discovery fetched from `fetchedFrom` speaks for the Bolt server `boltTarget`: a discovery document URL
 * on the same host name with the same encryption (https for a +s or +ssc Bolt URL, http for a plain one). Ports
 * are not compared: a server answers discovery on its HTTP, HTTPS and Bolt ports alike.
 */
function discoverySpeaksFor(
  fetchedFrom: unknown,
  boltTarget: unknown
): boolean {
  if (typeof boltTarget !== 'string') return false
  const origin = discoveryDocumentOrigin(fetchedFrom)
  const server = boltServer(boltTarget)
  return (
    !!origin &&
    !!server &&
    origin.host === server.host &&
    origin.secure === encryptedBolt(boltTarget)
  )
}

/** A list accepted for `boltTarget`; an empty list carries no server. */
function acceptedFor(
  boltTarget: string,
  providers: SSOProvider[] | undefined
): ProviderList {
  return providers?.length
    ? { SSOProviders: providers, SSOProvidersFor: boltTarget }
    : { SSOProviders: NONE }
}

/**
 * The discovery address Browser derives for a Bolt URL a user named (a remembered server, a connect URL or a
 * link's connection): the same host and encryption, and the port as written, or the scheme's default port when
 * the URL names none (`neo4j+s://db.test` is asked at `https://db.test`, port 443). Null for an unusable URL.
 */
function derivedDiscoveryOrigin(
  askedFor: string
): { host: string; port: string; secure: boolean } | null {
  const rest = askedFor.trim().replace(/^[A-Za-z][A-Za-z0-9+.-]*:\/\//, '')
  if (!rest) return null
  try {
    // A scheme without a default port, so that an absent port stays absent.
    const parsed = new URL(`bolt://${rest}`)
    if (!parsed.hostname) return null
    const secure = encryptedBolt(askedFor)
    return {
      host: parsed.hostname.toLowerCase(),
      port: parsed.port || (secure ? '443' : '80'),
      secure
    }
  } catch {
    return null
  }
}

/**
 * The one entry point for providers found by fetching discovery: kept, for `boltTarget`, only when the discovery
 * document was served by that server's own host; otherwise none. The list is from the server's own address when
 * it was fetched from the target's Bolt port, or from the address Browser derived itself for `askedFor`, the Bolt
 * URL the user named for this source (a link's discovery URL names no server and never is).
 */
export function vouchedProviders(
  fetchedFrom: string | undefined,
  boltTarget: string | undefined,
  providers: SSOProvider[] | undefined,
  askedFor?: string
): ProviderList {
  if (!boltTarget || !discoverySpeaksFor(fetchedFrom, boltTarget))
    return { SSOProviders: NONE }
  const list = acceptedFor(boltTarget, providers)
  const origin = discoveryDocumentOrigin(fetchedFrom)
  const derived = askedFor ? derivedDiscoveryOrigin(askedFor) : null
  const own =
    origin?.port === boltServer(boltTarget)?.port ||
    (!!origin &&
      !!derived &&
      origin.host === derived.host &&
      origin.port === derived.port &&
      origin.secure === derived.secure)
  return list.SSOProviders?.length && own ? { ...list, ownAddress: true } : list
}

/**
 * The serving server's own discovery endpoint speaks for the Bolt server it advertises (behind a proxy that may be
 * another host name than the page's).
 */
export function hostingProviders(
  hostingBolt: string,
  providers: SSOProvider[] | undefined
): HostingDiscovery {
  return { host: hostingBolt, ...acceptedFor(hostingBolt, providers) }
}

/**
 * The serving server's providers offered for `target`, a connection to that same server (the caller has checked
 * that it is): the list is tagged for the address the connection uses.
 */
export function hostingProvidersFor(
  target: string,
  hosting: HostingDiscovery
): ProviderList {
  return acceptedFor(target, hosting.SSOProviders)
}

/**
 * One list for `target` from several discovery answers: only lists accepted for that server contribute, those
 * fetched from its own address first (a root document on another port of the same host comes after them), each
 * group in the given order, and the first entry for a provider id is kept.
 */
export function mergedProviders(
  target: string,
  lists: ProviderList[]
): ProviderList {
  const merged: SSOProvider[] = []
  const seen = new Set<string>()
  const ordered = [
    ...lists.filter(list => list.ownAddress),
    ...lists.filter(list => !list.ownAddress)
  ]
  for (const list of ordered)
    for (const provider of providersFor(target, list))
      if (!seen.has(provider.id)) {
        seen.add(provider.id)
        merged.push(provider)
      }
  return acceptedFor(target, merged)
}

/** Whether a provider list may be offered for `host`: an empty list always may (it offers nothing). */
export function belongsTo(
  host: unknown,
  list: ProviderList | null | undefined
): boolean {
  return (
    !list?.SSOProviders?.length ||
    sameCredentialServer(list.SSOProvidersFor, host)
  )
}

/** The providers that may be offered or used for `host`: the list's own when it was accepted for that server. */
export function providersFor(
  host: unknown,
  list: ProviderList | null | undefined
): SSOProvider[] {
  return list?.SSOProviders?.length && belongsTo(host, list)
    ? list.SSOProviders
    : NONE
}

/**
 * A connection (or discovery result) whose providers are its own: a list accepted for another server, or one that
 * carries no server (stored by an older Browser or planted), is replaced by `fallback` when that belongs to the
 * host, else by none. A foreign list never replaces a server's own.
 */
export function withOwnProviders<T extends ProviderList & { host?: unknown }>(
  value: T,
  fallback?: ProviderList | null
): T {
  if (belongsTo(value.host, value)) return value
  const own = fallback && belongsTo(value.host, fallback) ? fallback : null
  return {
    ...value,
    SSOProviders: own?.SSOProviders ?? NONE,
    SSOProvidersFor: own?.SSOProviders?.length ? own.SSOProvidersFor : undefined
  }
}

/** The host name of the identity provider a provider's sign-in goes to, for display. */
export function identityProviderHost(provider: SSOProvider): string | null {
  for (const url of [
    provider.auth_endpoint,
    provider.well_known_discovery_uri,
    provider.issuer
  ]) {
    if (typeof url !== 'string') continue
    try {
      const { host } = new URL(url)
      if (host) return host
    } catch {}
  }
  return null
}
