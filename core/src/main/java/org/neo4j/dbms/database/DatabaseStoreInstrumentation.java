/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.neo4j.dbms.database;

/**
 * Trusted host instrumentation of the steps of database administration that can fail outside the system
 * transaction: resolving databases from the committed system graph, writing the dump a drop asks for, and deleting
 * a dropped database's store. A callback that throws fails that step, exactly as an unreadable system graph, a
 * dump that cannot be written or an undeletable file would.
 */
public interface DatabaseStoreInstrumentation {
    DatabaseStoreInstrumentation NONE = new DatabaseStoreInstrumentation() {};

    /** Called before databases are resolved from the committed system graph. */
    default void resolvingDatabases() {}

    /**
     * Called after a database dropped with {@code DUMP DATA} has been stopped and before its dump is written; for
     * a dropped database that is not registered, before its dump is written.
     *
     * @param databaseName the name of the dropped database
     */
    default void dumpingStore(String databaseName) {}

    /**
     * Called after a dropped database has been stopped, removed from the repository and prepared to drop, and
     * before its store is deleted; for a dropped database that is not registered, before its store is deleted.
     *
     * @param databaseName the name of the dropped database
     */
    default void deletingStore(String databaseName) {}
}
