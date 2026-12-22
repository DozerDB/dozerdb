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

import org.neo4j.logging.InternalLog;
import org.neo4j.logging.Neo4jLogMessage;
import org.neo4j.logging.Neo4jMessageSupplier;

/**
 * Forwards every {@link InternalLog} call unchanged. A subclass overrides the calls it observes or rewrites, so a
 * changed upstream overload fails compilation instead of being missed.
 */
public class ForwardingLog implements InternalLog {
    protected final InternalLog source;

    public ForwardingLog(InternalLog source) {
        this.source = source;
    }

    @Override
    public boolean isDebugEnabled() {
        return source.isDebugEnabled();
    }

    @Override
    public void debug(Neo4jLogMessage message) {
        source.debug(message);
    }

    @Override
    public void debug(Neo4jMessageSupplier supplier) {
        source.debug(supplier);
    }

    @Override
    public void debug(String message) {
        source.debug(message);
    }

    @Override
    public void debug(String message, Throwable throwable) {
        source.debug(message, throwable);
    }

    @Override
    public void debug(String format, Object... arguments) {
        source.debug(format, arguments);
    }

    @Override
    public void info(Neo4jLogMessage message) {
        source.info(message);
    }

    @Override
    public void info(Neo4jMessageSupplier supplier) {
        source.info(supplier);
    }

    @Override
    public void info(String message) {
        source.info(message);
    }

    @Override
    public void info(String message, Throwable throwable) {
        source.info(message, throwable);
    }

    @Override
    public void info(String format, Object... arguments) {
        source.info(format, arguments);
    }

    @Override
    public void warn(Neo4jLogMessage message) {
        source.warn(message);
    }

    @Override
    public void warn(Neo4jMessageSupplier supplier) {
        source.warn(supplier);
    }

    @Override
    public void warn(String message) {
        source.warn(message);
    }

    @Override
    public void warn(String message, Throwable throwable) {
        source.warn(message, throwable);
    }

    @Override
    public void warn(String format, Object... arguments) {
        source.warn(format, arguments);
    }

    @Override
    public void error(Neo4jLogMessage message) {
        source.error(message);
    }

    @Override
    public void error(Neo4jMessageSupplier supplier) {
        source.error(supplier);
    }

    @Override
    public void error(Neo4jLogMessage message, Throwable throwable) {
        source.error(message, throwable);
    }

    @Override
    public void error(String message) {
        source.error(message);
    }

    @Override
    public void error(String message, Throwable throwable) {
        source.error(message, throwable);
    }

    @Override
    public void error(String format, Object... arguments) {
        source.error(format, arguments);
    }
}
