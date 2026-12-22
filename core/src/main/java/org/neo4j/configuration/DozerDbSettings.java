/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.neo4j.configuration;

import static org.neo4j.configuration.SettingConstraints.min;
import static org.neo4j.configuration.SettingImpl.newBuilder;
import static org.neo4j.configuration.SettingValueParsers.BOOL;
import static org.neo4j.configuration.SettingValueParsers.INT;

import org.neo4j.annotations.api.PublicApi;
import org.neo4j.annotations.service.ServiceProvider;
import org.neo4j.graphdb.config.Setting;

@ServiceProvider
@PublicApi
public class DozerDbSettings implements SettingsDeclaration {
    @Description(
            "Ordered authentication providers. Native Basic and explicitly selected OIDC access tokens are separate dispatch paths.")
    public static final Setting<java.util.List<String>> authentication_providers = newBuilder(
                    "dbms.security.authentication_providers",
                    org.neo4j.configuration.SettingValueParsers.listOf(
                            org.neo4j.configuration.SettingValueParsers.STRING),
                    java.util.List.of("native"))
            .build();

    @Description(
            "Authorization sources for authenticated providers. External group mappings use the common role policy.")
    public static final Setting<java.util.List<String>> authorization_providers = newBuilder(
                    "dbms.security.authorization_providers",
                    org.neo4j.configuration.SettingValueParsers.listOf(
                            org.neo4j.configuration.SettingValueParsers.STRING),
                    java.util.List.of("native"))
            .build();

    @Description(
            "Require a local user linked to the external identity (SET AUTH 'oidc-<provider>' {SET ID ...}) before an "
                    + "OIDC login succeeds; the linked user's name, status, home database and native roles then apply. "
                    + "When false, user auth providers have no effect and external identities are never associated "
                    + "with local users.")
    public static final Setting<Boolean> require_local_user =
            newBuilder("dbms.security.require_local_user", BOOL, false).build();

    @Description(
            "Require authenticated encrypted client connectors and refuse insecure connector combinations at startup. "
                    + "Does not establish database roles or cryptographic certification.")
    public static final Setting<Boolean> security_hardened =
            newBuilder("dbms.security.hardened", BOOL, false).build();

    @Description(
            "Write successful native authentication to the security log. Failures and required security evidence are unaffected.")
    public static final Setting<Boolean> log_successful_authentication = newBuilder(
                    "dbms.security.log_successful_authentication", BOOL, true)
            .build();

    @Description(
            "Maximum authentication/denial events queued in memory, plus one in-flight event. When it is full, an event is written to the security log by the thread that raised it; none is dropped for want of room.")
    public static final Setting<Integer> authentication_event_queue_capacity = newBuilder(
                    "dbms.security.authentication_event_queue_capacity", INT, 256)
            .addConstraint(min(16))
            .addConstraint(SettingConstraints.max(4096))
            .build();

    private static final String NO_AUTHENTICATION_CACHE =
            "Not supported: DozerDB has no authentication cache. It verifies every login and checks the policy for"
                    + " every transaction. Setting this stops startup under strict configuration validation and is"
                    + " ignored with a warning otherwise.";

    @Description(NO_AUTHENTICATION_CACHE)
    public static final Setting<String> auth_cache_ttl = newBuilder(
                    "dbms.security.auth_cache_ttl", org.neo4j.configuration.SettingValueParsers.STRING, null)
            .build();

    @Description(NO_AUTHENTICATION_CACHE)
    public static final Setting<String> auth_cache_use_ttl = newBuilder(
                    "dbms.security.auth_cache_use_ttl", org.neo4j.configuration.SettingValueParsers.STRING, null)
            .build();

    @Description(NO_AUTHENTICATION_CACHE)
    public static final Setting<String> auth_cache_max_capacity = newBuilder(
                    "dbms.security.auth_cache_max_capacity", org.neo4j.configuration.SettingValueParsers.STRING, null)
            .build();

    private static final Integer MINIMUM_DATABASES = 2;

    @Description(
            "The maximum number of databases that can be created in the system. The configuration option is the same for Neo4j Enterprise.  'dbms.max_databases'  The default is 100.")
    public static final Setting<Integer> max_databases = newBuilder("dbms.max_databases", INT, 100)
            .addConstraint(min(MINIMUM_DATABASES))
            .dynamic()
            .build();
}
