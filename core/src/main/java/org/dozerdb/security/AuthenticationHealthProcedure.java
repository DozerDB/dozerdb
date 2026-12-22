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

import java.util.stream.Stream;
import org.neo4j.kernel.api.procedure.SystemProcedure;
import org.neo4j.procedure.Admin;
import org.neo4j.procedure.Context;
import org.neo4j.procedure.Description;
import org.neo4j.procedure.Mode;
import org.neo4j.procedure.Procedure;

/** Read-only diagnostics remain available when ordinary event delivery is degraded. */
public final class AuthenticationHealthProcedure {
    @Context
    public ProviderEvents.HealthSource health;

    @Admin
    @SystemProcedure
    @Procedure(name = "dozerdb.security.authenticationHealth", mode = Mode.READ)
    @Description(
            "Inspect bounded ordinary provider-event delivery and gaps; logger appends are not durability acknowledgments.")
    public Stream<ProviderEvents.Health> status() {
        return Stream.of(health.snapshot());
    }
}
