/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.dozerdb.metrics.collectors;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.Optional;
import org.dozerdb.metrics.Await;
import org.dozerdb.metrics.JmxQueries;
import org.dozerdb.metrics.MetricsServers;
import org.dozerdb.metrics.settings.MetricsSettings;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.graphdb.GraphDatabaseService;
import org.neo4j.graphdb.Node;
import org.neo4j.graphdb.RelationshipType;
import org.neo4j.graphdb.Transaction;
import org.neo4j.harness.Neo4j;

/**
 * The database data count metrics and the deprecated database data metrics (Operations Manual 2026.11, "Database
 * data count metrics" and "Database data metrics") as an administrator observes them:
 * {@code CALL dbms.queryJmx("neo4j.metrics:name=neo4j.database.neo4j.neo4j.count.<metric>")} and
 * {@code ...neo4j.database.neo4j.ids_in_use.<metric>}. The server runs with the default
 * {@code server.metrics.filter}, whose {@code *.neo4j.count.*} and {@code *ids_in_use*} entries admit every row
 * (the count names keep the manual's literal {@code neo4j.count} segment). Each test provokes the real change on the default database and reads the
 * gauges through the system database.
 */
class EntityCountMetricsIT {

    private static final String OBJECT_NAME_PREFIX = "neo4j.metrics:name=neo4j.database.neo4j.";

    private static Neo4j neo4j;
    private static GraphDatabaseService db;
    private static GraphDatabaseService system;

    @BeforeAll
    static void startServerWithTheDefaultFilter() {
        neo4j = MetricsServers.start(builder -> {});
        db = neo4j.defaultDatabaseService();
        system = neo4j.databaseManagementService().database("system");
    }

    @AfterAll
    static void stopServer() {
        if (neo4j != null) {
            neo4j.close();
        }
    }

    @Test
    void creatingNodesRaisesTheNodeCountByTheirNumber() {
        long nodes = gauge("neo4j.count.node");

        try (Transaction tx = db.beginTx()) {
            for (int node = 0; node < 7; node++) {
                tx.createNode();
            }
            tx.commit();
        }

        assertThat(gauge("neo4j.count.node")).as("neo4j.count.node").isEqualTo(nodes + 7);
    }

    /**
     * Relationships of three new types between fresh nodes: the relationship count rises by their number, the
     * relationship type count by the number of new types (a type id is generated once per new type name).
     */
    @Test
    void creatingRelationshipsOfNewTypesRaisesTheRelationshipAndRelationshipTypeCounts() {
        long relationships = gauge("neo4j.count.relationship");
        long types = gauge("neo4j.count.relationship_types");

        try (Transaction tx = db.beginTx()) {
            Node from = tx.createNode();
            for (String type : new String[] {"COUNTED_A", "COUNTED_B", "COUNTED_C"}) {
                for (int relationship = 0; relationship < 2; relationship++) {
                    from.createRelationshipTo(tx.createNode(), RelationshipType.withName(type));
                }
            }
            tx.commit();
        }

        assertThat(gauge("neo4j.count.relationship"))
                .as("neo4j.count.relationship")
                .isEqualTo(relationships + 6);
        assertThat(gauge("neo4j.count.relationship_types"))
                .as("neo4j.count.relationship_types")
                .isEqualTo(types + 3);
    }

    /**
     * The deprecated ids-in-use gauges on a database in Neo4j's default {@code block} format (the {@code db.format}
     * default since Neo4j 2026.11): a fresh node or relationship raises its gauge by one, a fresh relationship type
     * takes a new id each, and {@code ids_in_use.property} is always {@code -1}, as the Operations Manual 2026.11
     * documents ("The metric does not report values for databases in block format and always reports -1 instead").
     * Nothing in this class deletes, so no id is reused.
     */
    @Test
    void creatingEntitiesRaisesTheDeprecatedIdsInUseGaugesAndTheBlockFormatReportsNoPropertyIds() {
        long nodeIds = gauge("ids_in_use.node");
        long relationshipIds = gauge("ids_in_use.relationship");
        long typeIds = gauge("ids_in_use.relationship_type");

        createFiveNodesWithPropertiesAndFourRelationshipsOfTwoNewTypes(db, "BLOCK_IDS_IN_USE_");

        assertThat(gauge("ids_in_use.node")).as("ids_in_use.node").isEqualTo(nodeIds + 5);
        assertThat(gauge("ids_in_use.relationship"))
                .as("ids_in_use.relationship")
                .isEqualTo(relationshipIds + 4);
        assertThat(gauge("ids_in_use.relationship_type"))
                .as("ids_in_use.relationship_type")
                .isEqualTo(typeIds + 2);
        assertThat(gauge("ids_in_use.property"))
                .as("ids_in_use.property (block format)")
                .isEqualTo(-1L);
    }

    /**
     * A database in the record ({@code aligned}) format, as every store created before Neo4j 2026.11 is, counts the
     * ids its id generators have handed out: a fresh node, relationship or relationship type takes a new id each, and
     * every node with one property takes at least one property record.
     */
    @Test
    void aRecordFormatDatabaseCountsTheIdsItsStoreHasGeneratedPropertiesIncluded() {
        // A second server in this JVM: its own prefix keeps its MBeans apart from the class's server.
        String prefix = "record";
        String names = prefix + ".metrics:name=" + prefix + ".database.neo4j.";
        try (Neo4j record =
                MetricsServers.start(builder -> builder.withConfig(GraphDatabaseSettings.db_format, "aligned")
                        .withConfig(MetricsSettings.metrics_prefix, prefix))) {
            GraphDatabaseService recordDb = record.defaultDatabaseService();
            GraphDatabaseService recordSystem =
                    record.databaseManagementService().database("system");
            long nodeIds = gauge(recordSystem, names, "ids_in_use.node");
            long relationshipIds = gauge(recordSystem, names, "ids_in_use.relationship");
            long typeIds = gauge(recordSystem, names, "ids_in_use.relationship_type");
            long propertyIds = gauge(recordSystem, names, "ids_in_use.property");
            assertThat(propertyIds).as("ids_in_use.property (record format)").isNotNegative();

            createFiveNodesWithPropertiesAndFourRelationshipsOfTwoNewTypes(recordDb, "RECORD_IDS_IN_USE_");

            assertThat(gauge(recordSystem, names, "ids_in_use.node"))
                    .as("ids_in_use.node")
                    .isEqualTo(nodeIds + 5);
            assertThat(gauge(recordSystem, names, "ids_in_use.relationship"))
                    .as("ids_in_use.relationship")
                    .isEqualTo(relationshipIds + 4);
            assertThat(gauge(recordSystem, names, "ids_in_use.relationship_type"))
                    .as("ids_in_use.relationship_type")
                    .isEqualTo(typeIds + 2);
            assertThat(gauge(recordSystem, names, "ids_in_use.property"))
                    .as("ids_in_use.property (record format)")
                    .isGreaterThanOrEqualTo(propertyIds + 5);
        }
    }

    private static void createFiveNodesWithPropertiesAndFourRelationshipsOfTwoNewTypes(
            GraphDatabaseService database, String typePrefix) {
        try (Transaction tx = database.beginTx()) {
            Node from = tx.createNode();
            from.setProperty("in_use", 1);
            for (int relationship = 0; relationship < 4; relationship++) {
                Node to = tx.createNode();
                to.setProperty("in_use", relationship);
                from.createRelationshipTo(to, RelationshipType.withName(typePrefix + (relationship % 2)));
            }
            tx.commit();
        }
    }

    /**
     * The default {@code server.metrics.filter} admits these ten rows for every database:
     * {@code *.neo4j.count.*} matches the literal {@code neo4j.count} segment, {@code *ids_in_use*}
     * and {@code *store.size*} the rest; nothing undocumented ({@code store.size.total}) is registered.
     */
    @Test
    void theDefaultFilterAdmitsTheCountIdsInUseAndStoreSizeGaugesOfEveryDatabase() {
        for (String database : new String[] {"neo4j", "system"}) {
            String names = "neo4j.metrics:name=neo4j.database." + database + ".";
            assertThat(JmxQueries.names(system, names + "neo4j.count.*"))
                    .as("count metrics of " + database)
                    .containsExactly(
                            names + "neo4j.count.node",
                            names + "neo4j.count.relationship",
                            names + "neo4j.count.relationship_types");
            assertThat(JmxQueries.names(system, names + "ids_in_use.*"))
                    .as("ids_in_use metrics of " + database)
                    .containsExactly(
                            names + "ids_in_use.node",
                            names + "ids_in_use.property",
                            names + "ids_in_use.relationship",
                            names + "ids_in_use.relationship_type");
            assertThat(JmxQueries.names(system, names + "store.size.*"))
                    .as("store size metrics of " + database)
                    .containsExactly(
                            names + "store.size.available_reserved",
                            names + "store.size.database",
                            names + "store.size.full");
        }
    }

    /**
     * Counts and store sizes follow the database (Operations Manual 2026.11: "Database metrics are only available
     * during the lifetime of the database"): a created database brings its own, counting its own nodes, and a
     * dropped one takes them away. DozerDB does not accept the {@code WAIT} clause, so the test polls
     * {@code SHOW DATABASES}.
     */
    @Test
    void aCreatedDatabaseHasItsOwnCountAndStoreSizeMetricsUntilItIsDropped() {
        String database = "counted";
        String names = "neo4j.metrics:name=neo4j.database." + database + ".";
        execute("CREATE DATABASE " + database);
        awaitStatus(database, Optional.of("online"));
        Object nodes = JmxQueries.value(system, names + "neo4j.count.node");
        assertThat(nodes).as("neo4j.count.node of the created database").isEqualTo(0L);
        assertThat(JmxQueries.value(system, names + "store.size.database"))
                .as("store.size.database of the created database")
                .isInstanceOf(Long.class);

        try (Transaction tx =
                neo4j.databaseManagementService().database(database).beginTx()) {
            tx.createNode();
            tx.commit();
        }
        assertThat(JmxQueries.value(system, names + "neo4j.count.node"))
                .as("the created database counts its own node")
                .isEqualTo(1L);

        execute("DROP DATABASE " + database);
        awaitStatus(database, Optional.empty());
        assertThat(JmxQueries.names(system, names + "*"))
                .as("metrics of the dropped database")
                .isEmpty();
    }

    private static void execute(String cypher) {
        try (Transaction tx = system.beginTx()) {
            tx.execute(cypher).close();
            tx.commit();
        }
    }

    /** Polls {@code SHOW DATABASES} until the database reports the status, or is gone when none is expected. */
    private static void awaitStatus(String database, Optional<String> status) {
        Await.until(database + " has status " + status.orElse("<absent>"), () -> {
            try (Transaction tx = system.beginTx()) {
                return tx
                        .execute(
                                "SHOW DATABASES YIELD name, currentStatus WHERE name = $name RETURN currentStatus",
                                Map.of("name", database))
                        .stream()
                        .map(row -> (String) row.get("currentStatus"))
                        .findFirst()
                        .equals(status);
            }
        });
    }

    /** The {@code Value} attribute of a gauge of the default database, as cypher-shell {@code :sysinfo} reads it. */
    private static long gauge(String metric) {
        return gauge(system, OBJECT_NAME_PREFIX, metric);
    }

    private static long gauge(GraphDatabaseService systemDatabase, String names, String metric) {
        Object value = JmxQueries.value(systemDatabase, names + metric);
        assertThat(value).as("Value of " + metric).isInstanceOf(Long.class);
        return (Long) value;
    }
}
