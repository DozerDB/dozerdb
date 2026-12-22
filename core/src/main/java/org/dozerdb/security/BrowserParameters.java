/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.dozerdb.security;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.neo4j.configuration.SettingValueParser;

/**
 * The provider settings the discovery endpoint hands to Browser. Browser is a public client: it holds no
 * secret, and it sets the parameters that bind an authorization to its PKCE transaction itself. A secret, a
 * response type other than {@code code} or a challenge method other than {@code S256} refuses startup; a
 * configured value for a parameter Browser sets itself is ignored, as Browser always ignored it, and is named
 * in a startup warning. Messages name the setting and key, never a value.
 *
 * <p>Browser applies the same lists and loopback rule again to what discovery hands it
 * (browser/src/shared/services/sso/pkceFlow.ts); scripts/tests/test_browser_sso_parameters.py checks that the two
 * copies match.
 */
final class BrowserParameters {
    /** Keys a public client must never receive. */
    private static final Set<String> SECRETS = Set.of("client_secret", "client_assertion", "client_assertion_type");

    /** Browser sets these on every authorization request. */
    static final Set<String> AUTHORIZATION_OWNED = Set.of(
            "redirect_uri",
            "state",
            "nonce",
            "code_challenge",
            "code_challenge_method",
            "response_mode",
            "request",
            "request_uri");

    /** {@code auth_params} may not replace the client or response type of {@code params} either. */
    static final Set<String> EXTRA_AUTHORIZATION_OWNED =
            union(AUTHORIZATION_OWNED, Set.of("client_id", "response_type"));

    /** Browser sets these on every token request. */
    static final Set<String> TOKEN_OWNED =
            Set.of("grant_type", "code", "code_verifier", "redirect_uri", "client_id", "refresh_token");

    private BrowserParameters() {}

    static void validate(String setting, Map<String, String> value) {
        for (var key : value.keySet())
            if (SECRETS.contains(key))
                throw new IllegalArgumentException(setting + " must not contain " + key
                        + ": Browser is a public client and receives every value through discovery. Configure the IdP"
                        + " client as a public client with Authorization Code and S256 PKCE, without a secret.");
        if (value.containsKey("response_type") && !value.get("response_type").equals("code"))
            throw new IllegalArgumentException(setting
                    + " response_type must be code: Browser uses Authorization Code with S256 PKCE only;"
                    + " implicit and hybrid response types are unsupported.");
        if (value.containsKey("code_challenge_method")
                && !value.get("code_challenge_method").equals("S256"))
            throw new IllegalArgumentException(setting
                    + " code_challenge_method supports S256 only; reconfigure the IdP client to require S256 PKCE.");
    }

    /** The entries Browser receives: every key except those it sets itself, which are reported as ignored. */
    static Map<String, String> advertised(
            String setting, Map<String, String> value, Set<String> owned, Consumer<String> warn) {
        var kept = new LinkedHashMap<String, String>();
        value.forEach((key, entry) -> {
            if (owned.contains(key))
                warn.accept(setting + " " + key
                        + " is ignored: Browser sets it for each sign-in. Remove it from the configuration.");
            else kept.put(key, entry);
        });
        return kept;
    }

    private static Set<String> union(Set<String> a, Set<String> b) {
        var all = new HashSet<>(a);
        all.addAll(b);
        return Set.copyOf(all);
    }

    /** {@code auth_flow}: pkce is accepted in any letter case; implicit is refused with migration guidance. */
    record Flow(String setting) implements SettingValueParser<String> {
        @Override
        public String parse(String value) {
            String flow = value.trim().toLowerCase(Locale.ROOT);
            if (flow.equals("pkce")) return flow;
            if (flow.equals("implicit"))
                throw new IllegalArgumentException(setting
                        + "=implicit: implicit flow is unsupported. Reconfigure the IdP client for Authorization Code"
                        + " with S256 PKCE (public client, exact redirect URI, implicit flow disabled) and set "
                        + setting + "=pkce or remove the setting.");
            throw new IllegalArgumentException(setting + " supports pkce only");
        }

        @Override
        public String getDescription() {
            return "pkce (Authorization Code with S256 PKCE)";
        }

        @Override
        public Class<String> getType() {
            return String.class;
        }
    }

    /**
     * An absolute https URI without user information or fragment, or plain http to this machine for a development
     * identity provider.
     */
    record Endpoint(String setting) implements SettingValueParser<String> {
        private static final Pattern LOOPBACK =
                Pattern.compile("localhost|127(\\.\\d{1,3}){3}|\\[::1\\]", Pattern.CASE_INSENSITIVE);

        @Override
        public String parse(String value) {
            URI uri;
            try {
                uri = new URI(value.trim());
            } catch (URISyntaxException invalid) {
                throw refused();
            }
            var scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            var host = uri.getHost();
            var secure = scheme.equals("https")
                    || (scheme.equals("http")
                            && host != null
                            && LOOPBACK.matcher(host).matches());
            if (!secure || host == null || uri.getRawUserInfo() != null || uri.getRawFragment() != null)
                throw refused();
            return uri.toString();
        }

        private IllegalArgumentException refused() {
            return new IllegalArgumentException(
                    setting + " must be an absolute https URI (plain http only to localhost, 127.0.0.0/8 or [::1])");
        }

        @Override
        public String getDescription() {
            return "an absolute https URI, or plain http to localhost, 127.0.0.0/8 or [::1]";
        }

        @Override
        public Class<String> getType() {
            return String.class;
        }
    }
}
