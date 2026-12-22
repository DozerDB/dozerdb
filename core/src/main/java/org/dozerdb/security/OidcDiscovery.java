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

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.neo4j.configuration.Config;
import org.neo4j.configuration.DozerDbSettings;
import org.neo4j.logging.InternalLog;
import org.neo4j.server.config.AuthConfigProvider;
import org.neo4j.server.rest.repr.ListRepresentation;
import org.neo4j.server.rest.repr.MappingRepresentation;
import org.neo4j.server.rest.repr.MappingSerializer;

/**
 * What DozerDB adds to the discovery responses. On the HTTP {@code /} document, {@code neo4j_edition} is
 * {@code DozerDB}: Neo4j writes the internal edition flag there, which DozerDB sets to {@code enterprise} for the
 * features it adds and which says nothing about the license. {@code dbms.components()} keeps the flag's value, since
 * open source clients choose their constraints by it.
 *
 * <p>The {@code auth_config} section of the HTTP and Bolt responses: the configured OIDC providers that
 * have a Browser client ({@code params} with a {@code client_id}), in authentication-provider order. It carries
 * only what a public client needs; trust anchors, audiences and role mappings stay on the server. A server
 * without such a provider sends no section, as Community does. Parameters Browser sets itself are left out and
 * named in a startup warning.
 */
public final class OidcDiscovery implements AuthConfigProvider {
    static final String EDITION = "DozerDB";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final List<Map<String, Object>> providers = new ArrayList<>();
    private final byte[] bytes;

    public OidcDiscovery(Config config, InternalLog log) {
        var groups = config.getGroups(OidcSettings.class);
        for (var name : config.get(DozerDbSettings.authentication_providers)) {
            var settings = OidcSettings.named(groups, name);
            if (settings == null) continue;
            var params = config.get(settings.params);
            if (params.get("client_id") == null) continue;
            var advertised = new LinkedHashMap<String, Object>();
            advertised.put("id", name);
            advertised.put("name", text(config.get(settings.display_name), settings.name()));
            advertised.put("auth_flow", config.get(settings.auth_flow));
            advertised.put("issuer", config.get(settings.issuer));
            putIfSet(advertised, "auth_endpoint", config.get(settings.auth_endpoint));
            putIfSet(advertised, "token_endpoint", config.get(settings.token_endpoint));
            putIfSet(advertised, "well_known_discovery_uri", config.get(settings.well_known_discovery_uri));
            var browserParams = BrowserParameters.advertised(
                    settings.qualified("params"), params, BrowserParameters.AUTHORIZATION_OWNED, log::warn);
            browserParams.putIfAbsent("response_type", "code");
            browserParams.putIfAbsent("scope", "openid");
            advertised.put("params", browserParams);
            advertised.put(
                    "auth_params",
                    BrowserParameters.advertised(
                            settings.qualified("auth_params"),
                            config.get(settings.auth_params),
                            BrowserParameters.EXTRA_AUTHORIZATION_OWNED,
                            log::warn));
            advertised.put(
                    "token_params",
                    BrowserParameters.advertised(
                            settings.qualified("token_params"),
                            config.get(settings.token_params),
                            BrowserParameters.TOKEN_OWNED,
                            log::warn));
            var clientConfig = new LinkedHashMap<String, String>();
            clientConfig.put("code_challenge_method", "S256");
            clientConfig.put("token_type_authentication", "access_token");
            var configured = config.get(settings.config);
            for (var key : List.of("token_type_principal", "principal"))
                if (configured.containsKey(key)) clientConfig.put(key, configured.get(key));
            advertised.put("config", clientConfig);
            advertised.put("visible", true);
            providers.add(advertised);
        }
        try {
            bytes = providers.isEmpty()
                    ? new byte[0]
                    : JSON.writeValueAsBytes(Map.of("auth_config", Map.of("oidc_providers", providers)));
        } catch (com.fasterxml.jackson.core.JsonProcessingException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    @Override
    public MappingRepresentation getRepresentation() {
        return new MappingRepresentation("auth_config") {
            @Override
            protected void serialize(MappingSerializer serializer) {
                // DiscoveryRepresentation writes the server's version and edition before this section, on the same
                // map, so this value takes the place of Neo4j's.
                serializer.putString("neo4j_edition", EDITION);
                if (providers.isEmpty()) return;
                serializer.putMapping("auth_config", new MappingRepresentation("auth_config") {
                    @Override
                    protected void serialize(MappingSerializer inner) {
                        inner.putList(
                                "oidc_providers",
                                new ListRepresentation(
                                        "oidc_provider",
                                        providers.stream()
                                                .map(OidcDiscovery::mapping)
                                                .toList()));
                    }
                });
            }
        };
    }

    @Override
    public byte[] getRepresentationAsBytes() {
        return bytes.clone();
    }

    @SuppressWarnings("unchecked")
    private static MappingRepresentation mapping(Map<String, ?> values) {
        return new MappingRepresentation("map") {
            @Override
            protected void serialize(MappingSerializer serializer) {
                values.forEach((key, value) -> {
                    if (value instanceof String text) serializer.putString(key, text);
                    else if (value instanceof Boolean flag) serializer.putBoolean(key, flag);
                    else serializer.putMapping(key, mapping((Map<String, ?>) value));
                });
            }
        };
    }

    private static String text(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private static void putIfSet(Map<String, Object> map, String key, String value) {
        if (value != null) map.put(key, value);
    }
}
