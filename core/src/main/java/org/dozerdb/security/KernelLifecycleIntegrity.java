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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.jar.JarFile;

/** Refuse startup when tested lifecycle hooks have been lost through packaging or class loading. */
public final class KernelLifecycleIntegrity {
    private static final String PACKAGE = "org/neo4j/kernel/impl/api/";
    private static final String MANIFEST = "META-INF/dozerdb/kernel-lifecycle.sha256";

    private KernelLifecycleIntegrity() {}

    public record Verification(String origin, String loader, int classes, String manifestSha256) {}

    /** Read only the owning artifact, never a classpath-first resource from another JAR. */
    public static Map<String, byte[]> verifiedClasses() {
        try {
            var origin = origin(KernelLifecycleIntegrity.class);
            var seen = new HashSet<String>();
            var classes = new LinkedHashMap<String, byte[]>();
            String manifest = new String(read(origin, MANIFEST), StandardCharsets.UTF_8);
            for (String line : manifest.lines().toList()) {
                String[] entry = line.split("  ", -1);
                if (entry.length != 2
                        || !entry[0].matches("[0-9a-f]{64}")
                        || !entry[1].matches(
                                "org/neo4j/kernel/impl/api/(KernelTransactionImplementation|KernelTransactions)(\\$[A-Za-z0-9_$]+)?\\.class")
                        || !seen.add(entry[1])) throw new IllegalStateException("Invalid lifecycle class manifest");
                byte[] bytes = read(origin, entry[1]);
                String digest = HexFormat.of()
                        .formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
                if (!digest.equals(entry[0]))
                    throw new IllegalStateException("Lifecycle class bytes differ: " + entry[1]);
                classes.put(entry[1], bytes);
            }
            // The approved enum adaptation removes two cyclic anonymous companions from this pinned baseline.
            if (seen.size() != 12
                    || !seen.contains(PACKAGE + "KernelTransactionImplementation.class")
                    || !seen.contains(PACKAGE + "KernelTransactions.class"))
                throw new IllegalStateException("Pinned lifecycle class family is incomplete or changed");
            return java.util.Collections.unmodifiableMap(classes);
        } catch (Exception | LinkageError failure) {
            throw new IllegalStateException(
                    "DozerDB lifecycle hook integrity failed; restore the matching core/plugin artifact and launcher classpath.",
                    failure);
        }
    }

    public static void verifyLoaded(Class<?> loaded) {
        try {
            if (loaded.getClassLoader() != KernelLifecycleIntegrity.class.getClassLoader()
                    || !origin(KernelLifecycleIntegrity.class).equals(origin(loaded)))
                throw new IllegalStateException(
                        "Lifecycle class already loaded from an incompatible origin: " + loaded.getName());
        } catch (Exception failure) {
            throw new IllegalStateException("DozerDB lifecycle hook integrity failed", failure);
        }
    }

    public static Verification verify() {
        try {
            var classes = verifiedClasses();
            for (String entry : classes.keySet()) {
                String name =
                        entry.substring(0, entry.length() - ".class".length()).replace('/', '.');
                verifyLoaded(Class.forName(name, false, KernelLifecycleIntegrity.class.getClassLoader()));
            }
            var origin = origin(KernelLifecycleIntegrity.class);
            return new Verification(
                    origin.toUri().toString(),
                    KernelLifecycleIntegrity.class.getClassLoader().getClass().getName(),
                    classes.size(),
                    HexFormat.of()
                            .formatHex(MessageDigest.getInstance("SHA-256").digest(read(origin, MANIFEST))));
        } catch (Exception | LinkageError failure) {
            throw new IllegalStateException(
                    "DozerDB lifecycle hook integrity failed; restore the matching core/plugin artifact and launcher classpath.",
                    failure);
        }
    }

    private static Path origin(Class<?> type) throws Exception {
        var source = type.getProtectionDomain().getCodeSource();
        if (source == null) throw new IllegalStateException("Lifecycle class origin is unavailable");
        return Path.of(source.getLocation().toURI()).toRealPath();
    }

    private static byte[] read(Path origin, String name) throws java.io.IOException {
        if (Files.isDirectory(origin)) return Files.readAllBytes(origin.resolve(name));
        try (var jar = new JarFile(origin.toFile())) {
            var entry = jar.getJarEntry(name);
            if (entry == null) throw new java.io.IOException("Lifecycle artifact entry is absent: " + name);
            try (var input = jar.getInputStream(entry)) {
                return input.readAllBytes();
            }
        }
    }
}
