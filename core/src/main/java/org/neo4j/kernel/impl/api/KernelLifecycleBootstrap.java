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

import java.lang.invoke.MethodHandles;
import java.util.Comparator;
import org.dozerdb.security.KernelLifecycleIntegrity;

/** Install the approved families before a stock wildcard classpath can resolve foreign copies. */
public final class KernelLifecycleBootstrap {
    private static boolean installed;

    private KernelLifecycleBootstrap() {}

    public static synchronized void install() {
        if (!installed) {
            var classes = KernelLifecycleIntegrity.verifiedClasses();
            var lookup = MethodHandles.lookup();
            // Direct interfaces precede hosts: defining a host can eagerly link its method return types.
            // Enum parents precede their implementing companions.
            // This order covers the exact pinned source families, without initializing arbitrary runtime code.
            var names = classes.keySet().stream()
                    .sorted(Comparator.comparingInt(KernelLifecycleBootstrap::rank)
                            .thenComparing(Comparator.naturalOrder()))
                    .toList();
            for (String entry : names) {
                byte[] bytes = classes.get(entry);
                try {
                    lookup.defineClass(bytes);
                } catch (LinkageError alreadyLoaded) {
                    // Never redefine: an existing compatible class is idempotent; foreign origin refuses startup.
                    String name = entry.substring(0, entry.length() - ".class".length())
                            .replace('/', '.');
                    try {
                        KernelLifecycleIntegrity.verifyLoaded(
                                Class.forName(name, false, KernelLifecycleBootstrap.class.getClassLoader()));
                    } catch (ClassNotFoundException | RuntimeException failure) {
                        throw new IllegalStateException(
                                "DozerDB lifecycle hook integrity failed before bootstrap", failure);
                    }
                } catch (IllegalAccessException failure) {
                    throw new IllegalStateException(
                            "DozerDB lifecycle hook integrity failed before bootstrap", failure);
                }
            }
            KernelLifecycleIntegrity.verify();
            installed = true;
        } else {
            KernelLifecycleIntegrity.verify();
        }
    }

    private static int rank(String entry) {
        if (entry.endsWith("$CommandDecorator.class")
                || entry.endsWith("$ExecutionContextFactory.class")
                || entry.endsWith("$KernelTransactionImplementationFactory.class")) return 0;
        if (!entry.contains("$")) return 1;
        // A companion's nested parent precedes it: the monitored pool extends the global one at this pin.
        if (entry.endsWith("$TransactionWriteState.class") || entry.endsWith("$GlobalKernelTransactionPool.class"))
            return 2;
        return 3;
    }
}
