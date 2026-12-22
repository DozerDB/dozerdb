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

import java.security.MessageDigest;
import java.security.MessageDigestSpi;
import java.security.NoSuchAlgorithmException;
import java.security.Provider;
import java.security.Security;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Counts the password-hashing work of this JVM's servers, so that a test compares the work of two logins without
 * measuring time. While open it is the JVM's first provider of SHA-256, the digest of Neo4j's password hash, and
 * hands every caller the JDK's own digest. A digest that a stored credential asks for while it checks a password
 * ({@code SystemGraphCredential.matchesPassword}) is counted: once as a check, and once for every round it computes.
 * Every other use of SHA-256 passes through uncounted.
 */
public final class PasswordChecks implements AutoCloseable {
    private static final String ALGORITHM = "SHA-256";
    private static final String CREDENTIAL = "org.neo4j.server.security.SystemGraphCredential";
    private static final AtomicLong CHECKS = new AtomicLong();
    private static final AtomicLong ROUNDS = new AtomicLong();

    private final Counting provider;

    private PasswordChecks(Counting provider) {
        this.provider = provider;
    }

    public static PasswordChecks counted() throws NoSuchAlgorithmException {
        var provider = new Counting(MessageDigest.getInstance(ALGORITHM).getProvider());
        if (Security.insertProviderAt(provider, 1) == -1)
            throw new IllegalStateException("Password checks are already counted in this JVM");
        return new PasswordChecks(provider);
    }

    /** What has been counted so far; the difference of two of these is the work done between them. */
    public Work work() {
        return new Work(CHECKS.get(), ROUNDS.get());
    }

    /**
     * @param checks passwords checked against a stored credential
     * @param rounds digest rounds those checks computed
     */
    public record Work(long checks, long rounds) {
        public Work since(Work earlier) {
            return new Work(checks - earlier.checks, rounds - earlier.rounds);
        }
    }

    @Override
    public void close() {
        Security.removeProvider(provider.getName());
    }

    private static final class Counting extends Provider {
        Counting(Provider original) {
            super("DozerDbPasswordChecks", "1", "Counts the digests of password checks; test only");
            putService(new Service(this, "MessageDigest", ALGORITHM, Digest.class.getName(), null, null) {
                @Override
                public Object newInstance(Object parameter) throws NoSuchAlgorithmException {
                    boolean check = StackWalker.getInstance()
                            .walk(frames -> frames.anyMatch(
                                    frame -> frame.getClassName().equals(CREDENTIAL)
                                            && frame.getMethodName().equals("matchesPassword")));
                    if (check) CHECKS.incrementAndGet();
                    return new Digest(MessageDigest.getInstance(ALGORITHM, original), check);
                }
            });
        }
    }

    private static final class Digest extends MessageDigestSpi implements Cloneable {
        private MessageDigest original;
        private final boolean check;

        Digest(MessageDigest original, boolean check) {
            this.original = original;
            this.check = check;
        }

        @Override
        protected int engineGetDigestLength() {
            return original.getDigestLength();
        }

        @Override
        protected void engineUpdate(byte input) {
            original.update(input);
        }

        @Override
        protected void engineUpdate(byte[] input, int offset, int length) {
            original.update(input, offset, length);
        }

        @Override
        protected byte[] engineDigest() {
            if (check) ROUNDS.incrementAndGet();
            return original.digest();
        }

        @Override
        protected void engineReset() {
            original.reset();
        }

        @Override
        public Object clone() throws CloneNotSupportedException {
            var copy = (Digest) super.clone();
            copy.original = (MessageDigest) original.clone();
            return copy;
        }
    }
}
