/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.neo4j.cypher.internal.javacompat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.List;
import java.util.TreeSet;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.neo4j.kernel.impl.query.QuerySubscriber;

/**
 * Every client subscriber entry point of each engine kind is bound to the result release gate. A Neo4j upgrade that
 * adds a public {@code executeQuery} overload taking a {@link QuerySubscriber} would otherwise skip the gate silently.
 */
class ReleaseGatedEnginesTest {

    @ParameterizedTest(name = "{0}")
    @ValueSource(
            classes = {
                ReleaseGatedEngines.Standard.class,
                ReleaseGatedEngines.System.class,
                ReleaseGatedEngines.Snapshot.class,
                ReleaseGatedEngines.MultiVersion.class
            })
    void everyPublicSubscriberOverloadOfTheUpstreamEngineIsOverridden(Class<?> gated) {
        var upstream = gated.getSuperclass();
        List<Method> entryPoints = Arrays.stream(upstream.getMethods())
                .filter(method -> method.getName().equals("executeQuery"))
                .filter(method -> !method.isSynthetic() && !Modifier.isStatic(method.getModifiers()))
                .filter(method -> Arrays.asList(method.getParameterTypes()).contains(QuerySubscriber.class))
                .toList();
        assertFalse(entryPoints.isEmpty(), upstream + " exposes no subscriber entry point");

        var missing = new TreeSet<String>();
        for (Method entryPoint : entryPoints) {
            try {
                Method declared = gated.getDeclaredMethod(entryPoint.getName(), entryPoint.getParameterTypes());
                if (declared.isSynthetic()) missing.add(entryPoint.toGenericString());
            } catch (NoSuchMethodException absent) {
                missing.add(entryPoint.toGenericString());
            }
        }
        assertEquals(new TreeSet<String>(), missing, gated.getSimpleName() + " must gate every subscriber overload");
    }
}
