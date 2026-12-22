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

import java.util.Map;
import org.neo4j.annotations.service.ServiceProvider;
import org.neo4j.configuration.Description;
import org.neo4j.configuration.GroupSetting;
import org.neo4j.configuration.GroupSettingHelper;
import org.neo4j.configuration.SettingValueParser;
import org.neo4j.configuration.SettingValueParsers;
import org.neo4j.graphdb.config.Setting;

/** Administrator-selected provider settings. All settings are restart-required. */
@ServiceProvider
public final class OidcSettings implements GroupSetting {
    /** Provider lists name an OIDC provider {@code oidc-<name>}; {@code <name>} is its settings group. */
    static final String PROVIDER_PREFIX = "oidc-";

    private final String provider;

    @Description(
            "OIDC client configuration. Database authentication requires access_token; ID-token session display is independent.")
    public final Setting<Map<String, String>> config;

    @Description("Exact trusted issuer URL.")
    public final Setting<String> issuer;

    @Description("Required database resource audiences.")
    public final Setting<java.util.List<String>> audience;

    @Description("Explicit trusted HTTPS JWKS endpoint; overrides discovery.")
    public final Setting<String> jwks_uri;

    @Description("Trusted HTTPS discovery endpoint.")
    public final Setting<String> well_known_discovery_uri;

    @Description("Verified username claim.")
    public final Setting<String> username_claim;

    @Description("Verified groups claim.")
    public final Setting<String> groups_claim;

    @Description("Explicit semicolon-separated group=role1,role2 mapping; absence uses existing role names.")
    public final Setting<String> group_to_role_mapping;

    @Description(
            "Trusted HTTPS UserInfo endpoint; overrides the discovery document's. Called with the verified access token.")
    public final Setting<String> user_info_uri;

    @Description("Read the username claim from UserInfo for the token's verified subject instead of from the token.")
    public final Setting<Boolean> get_username_from_user_info;

    @Description("Read the groups claim from UserInfo for the token's verified subject instead of from the token.")
    public final Setting<Boolean> get_groups_from_user_info;

    @Description(
            "Documented as unused and kept so: no authorized-party or other check derives from it. A warning is logged "
                    + "when it is set. The Browser client ID is the client_id entry of the params map.")
    public final Setting<String> client_id;

    @Description(
            "Not a setting: the database audience is dbms.security.oidc.<provider>.audience. Any value refuses startup.")
    public final Setting<String> claims_audience;

    @Description("Optional PEM CA bundle for this provider only.")
    public final Setting<java.nio.file.Path> ca_bundle;

    @Description("Provider name that Browser shows on its sign-in button.")
    public final Setting<String> display_name;

    @Description("Browser authorization flow. Only pkce (Authorization Code with S256 PKCE) is supported.")
    public final Setting<String> auth_flow;

    @Description(
            "HTTPS (or local plain HTTP) authorization endpoint for Browser; otherwise Browser reads it from the discovery document.")
    public final Setting<String> auth_endpoint;

    @Description(
            "HTTPS (or local plain HTTP) token endpoint for Browser; otherwise Browser reads it from the discovery document.")
    public final Setting<String> token_endpoint;

    @Description("Browser public-client parameters: client_id, response_type=code and scope.")
    public final Setting<Map<String, String>> params;

    @Description(
            "Extra Browser authorization request parameters; parameters Browser sets itself are ignored with a warning.")
    public final Setting<Map<String, String>> auth_params;

    @Description(
            "Extra Browser token request parameters; client secrets are refused, parameters Browser sets itself are ignored.")
    public final Setting<Map<String, String>> token_params;

    public OidcSettings() {
        this("default");
    }

    public OidcSettings(String provider) {
        if (!provider.matches("[a-zA-Z0-9_-]{1,64}")) throw new IllegalArgumentException("Invalid OIDC provider name");
        this.provider = provider;
        issuer = setting("issuer", SettingValueParsers.STRING, null);
        audience = setting("audience", SettingValueParsers.listOf(SettingValueParsers.STRING), java.util.List.of());
        jwks_uri = setting("jwks_uri", SettingValueParsers.STRING, null);
        well_known_discovery_uri = setting("well_known_discovery_uri", SettingValueParsers.STRING, null);
        username_claim = setting("claims.username", SettingValueParsers.STRING, "sub");
        groups_claim = setting("claims.groups", SettingValueParsers.STRING, "groups");
        group_to_role_mapping = setting("authorization.group_to_role_mapping", SettingValueParsers.STRING, null);
        ca_bundle = setting("ca_bundle", SettingValueParsers.PATH, null);
        user_info_uri = setting("user_info_uri", SettingValueParsers.STRING, null);
        client_id = setting("client_id", SettingValueParsers.STRING, null);
        claims_audience = setting(
                "claims.audience",
                new SettingValueParser<String>() {
                    @Override
                    public String parse(String value) {
                        throw new IllegalArgumentException("dbms.security.oidc." + provider
                                + ".claims.audience is not supported; configure the database audience as dbms.security.oidc."
                                + provider + ".audience");
                    }

                    @Override
                    public String getDescription() {
                        return "unsupported; use audience";
                    }

                    @Override
                    public Class<String> getType() {
                        return String.class;
                    }
                },
                null);
        get_username_from_user_info = setting("get_username_from_user_info", SettingValueParsers.BOOL, false);
        get_groups_from_user_info = setting("get_groups_from_user_info", SettingValueParsers.BOOL, false);
        display_name = setting("display_name", SettingValueParsers.STRING, null);
        auth_flow = setting("auth_flow", new BrowserParameters.Flow(qualified("auth_flow")), "pkce");
        auth_endpoint = setting("auth_endpoint", new BrowserParameters.Endpoint(qualified("auth_endpoint")), null);
        token_endpoint = setting("token_endpoint", new BrowserParameters.Endpoint(qualified("token_endpoint")), null);
        params = browserMap("params");
        auth_params = browserMap("auth_params");
        token_params = browserMap("token_params");
        config = GroupSettingHelper.getBuilder(
                        getPrefix(),
                        name(),
                        "config",
                        new SettingValueParsers.MapPattern(null) {
                            @Override
                            public Map<String, String> parse(String value) {
                                var parsed = super.parse(value);
                                validate(parsed);
                                return parsed;
                            }

                            @Override
                            public void validate(Map<String, String> value) {
                                if (value.containsKey("code_challenge_method")
                                        && !value.get("code_challenge_method").equals("S256"))
                                    throw new IllegalArgumentException(
                                            "dbms.security.oidc." + provider
                                                    + ".config code_challenge_method supports S256 only; reconfigure the IdP client to require S256 PKCE.");
                                if (value.containsKey("token_type_authentication")
                                        && !value.get("token_type_authentication")
                                                .equals("access_token"))
                                    throw new IllegalArgumentException(
                                            "dbms.security.oidc." + provider
                                                    + ".config token_type_authentication requires access_token; migrate the IdP to issue a database-resource access token. ID tokens remain valid for separate Browser session/display use.");
                            }
                        },
                        Map.<String, String>of())
                .build();
    }

    @Override
    public String name() {
        return provider;
    }

    /** This provider's name in provider lists, discovery and Bolt realms: {@code oidc-<name>}. */
    public String providerName() {
        return PROVIDER_PREFIX + provider;
    }

    /** The settings group a provider-list entry names, or {@code null} when it names no configured OIDC provider. */
    static OidcSettings named(Map<String, OidcSettings> groups, String providerName) {
        return providerName.startsWith(PROVIDER_PREFIX)
                ? groups.get(providerName.substring(PROVIDER_PREFIX.length()))
                : null;
    }

    @Override
    public String getPrefix() {
        return "dbms.security.oidc";
    }

    String qualified(String suffix) {
        return getPrefix() + "." + provider + "." + suffix;
    }

    private Setting<Map<String, String>> browserMap(String suffix) {
        String name = qualified(suffix);
        return GroupSettingHelper.getBuilder(
                        getPrefix(),
                        name(),
                        suffix,
                        new SettingValueParsers.MapPattern(null) {
                            @Override
                            public Map<String, String> parse(String value) {
                                var parsed = super.parse(value);
                                validate(parsed);
                                return parsed;
                            }

                            @Override
                            public void validate(Map<String, String> value) {
                                BrowserParameters.validate(name, value);
                            }
                        },
                        Map.<String, String>of())
                .build();
    }

    private <T> Setting<T> setting(String suffix, SettingValueParser<T> parser, T value) {
        return GroupSettingHelper.getBuilder(getPrefix(), name(), suffix, parser, value)
                .build();
    }
}
