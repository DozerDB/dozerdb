/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.neo4j.kernel.impl.api;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Arrays;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.neo4j.kernel.api.KernelTransaction;

/**
 * The view of its parent that a worker receives guards the parent's open checks by name. This pins the names: a
 * renamed or added zero-argument open check on the pinned interface would otherwise pass through unguarded.
 */
class WorkerParentViewTest {
    @Test
    void theViewInterceptsEveryZeroArgumentOpenCheckOfTheKernelTransaction() {
        Set<String> openChecks = Arrays.stream(KernelTransaction.class.getMethods())
                .filter(method -> method.getParameterCount() == 0)
                .map(java.lang.reflect.Method::getName)
                .filter(name -> name.toLowerCase(java.util.Locale.ROOT).contains("open"))
                .collect(Collectors.toCollection(TreeSet::new));
        assertEquals(new TreeSet<>(AuthorizedKernelTransaction.WORKER_OPEN_CHECKS), openChecks);
    }
}
