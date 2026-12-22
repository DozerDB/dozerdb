/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.neo4j.kernel.impl.constraints;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.exceptions.Neo4jException;
import org.neo4j.harness.DozerDbBuilders;
import org.neo4j.harness.Neo4j;
import org.neo4j.internal.kernel.api.exceptions.schema.CreateConstraintFailureException;
import org.neo4j.internal.kernel.api.security.LoginContext;
import org.neo4j.internal.schema.EndpointType;
import org.neo4j.internal.schema.SchemaDescriptors;
import org.neo4j.kernel.api.KernelTransaction;
import org.neo4j.kernel.internal.GraphDatabaseAPI;

/**
 * Relationship key, relationship property type, relationship endpoint label and node label existence constraints,
 * enforced on writes made by a real Bolt client. Each kind is created, violated by a create and by a change to
 * existing data, and created over data that already violates it. The refusals are Neo4j's own: the status code
 * ({@code Neo.ClientError.Schema.ConstraintValidationFailed} on a write, {@code ConstraintCreationFailed} on a
 * constraint the data violates) and the message text of the exception classes Neo4j 2026.10.2 defines for each
 * violation ({@code IndexEntryConflictException}, {@code RelationshipPropertyExistenceException},
 * {@code PropertyTypeException}, {@code RelationshipEndpointLabelMissingLabelException},
 * {@code NodeLabelExistenceMissingLabelException}, {@code CreateConstraintFailureException}).
 *
 * <p>Neo4j creates endpoint label and label existence constraints only through a graph type
 * ({@code ALTER CURRENT GRAPH TYPE}), which DozerDB does not offer; this test creates them through the kernel's
 * schema write, the operation a graph type performs, and the client then writes against them.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ConstraintKindsIntegrationTest {
    private static final String VALIDATION = "Neo.ClientError.Schema.ConstraintValidationFailed";
    private static final String CREATION = "Neo.DatabaseError.Schema.ConstraintCreationFailed";

    private Neo4j neo4j;
    private Driver driver;

    @BeforeAll
    void start() {
        neo4j = DozerDbBuilders.newInProcessBuilder().withDisabledServer().build();
        driver = GraphDatabase.driver(neo4j.boltURI(), AuthTokens.none());
    }

    @AfterAll
    void stop() {
        if (driver != null) driver.close();
        if (neo4j != null) neo4j.close();
    }

    @Test
    void relationshipKey() {
        run("CREATE CONSTRAINT rel_key FOR ()-[r:KEYED]-() REQUIRE r.k IS RELATIONSHIP KEY");
        assertEquals("RELATIONSHIP_KEY", constraintType("rel_key"));
        run("CREATE (:End)-[:KEYED {k: 1}]->(:End)");

        refused(
                "CREATE (:End)-[:KEYED {k: 1}]->(:End)",
                VALIDATION,
                "Relationship\\(\\d+\\) already exists with type `KEYED` and property `k` = 1");
        refused(
                "CREATE (:End)-[:KEYED {other: 2}]->(:End)",
                VALIDATION,
                "Relationship\\(\\d+\\) with type `KEYED` must have the property `k`");
        refused(
                "MATCH ()-[r:KEYED {k: 1}]->() REMOVE r.k",
                VALIDATION,
                "Relationship\\(\\d+\\) with type `KEYED` must have the property `k`");
        refused(
                "MATCH (a:End)-[:KEYED {k: 1}]->(b:End) CREATE (a)-[:KEYED {k: 2}]->(b) WITH a, b"
                        + " MATCH (a)-[r:KEYED {k: 2}]->(b) SET r.k = 1",
                VALIDATION,
                "Relationship\\(\\d+\\) already exists with type `KEYED` and property `k` = 1");
        run("CREATE (:End)-[:KEYED {k: 2}]->(:End)");
        assertEquals(2, count("MATCH ()-[r:KEYED]->() RETURN count(r) AS n"));

        // Existing data that violates the key: a duplicate, and a relationship without the property.
        run("CREATE (:End)-[:KEYED_DUPLICATE {k: 1}]->(:End), (:End)-[:KEYED_DUPLICATE {k: 1}]->(:End)");
        refused(
                "CREATE CONSTRAINT rel_key_duplicate FOR ()-[r:KEYED_DUPLICATE]-() REQUIRE r.k IS RELATIONSHIP KEY",
                CREATION,
                "Unable to create Constraint\\(.*have the type `KEYED_DUPLICATE` and property `k` = 1");
        run("CREATE (:End)-[:KEYED_MISSING {other: 1}]->(:End)");
        refused(
                "CREATE CONSTRAINT rel_key_missing FOR ()-[r:KEYED_MISSING]-() REQUIRE r.k IS RELATIONSHIP KEY",
                CREATION,
                "Unable to create Constraint\\(.*Relationship\\(\\d+\\) with type `KEYED_MISSING` must have the"
                        + " property `k`");
        assertEquals(List.of("rel_key"), names("rel_key"));
    }

    @Test
    void relationshipPropertyType() {
        run("CREATE CONSTRAINT rel_type FOR ()-[r:TYPED]-() REQUIRE r.since IS :: INTEGER");
        assertEquals("RELATIONSHIP_PROPERTY_TYPE", constraintType("rel_type"));
        run("CREATE (:End)-[:TYPED {since: 2020}]->(:End), (:End)-[:TYPED]->(:End)");

        String wrongType = "Relationship\\(\\d+\\) with type `TYPED` required the property `since` to be of type"
                + " `INTEGER`, but was of type `STRING`\\.";
        refused("CREATE (:End)-[:TYPED {since: 'yesterday'}]->(:End)", VALIDATION, wrongType);
        refused("MATCH ()-[r:TYPED {since: 2020}]->() SET r.since = 'yesterday'", VALIDATION, wrongType);
        refused("MATCH ()-[r:TYPED]->() WHERE r.since IS NULL SET r.since = 'yesterday'", VALIDATION, wrongType);
        assertEquals(0, count("MATCH ()-[r:TYPED]->() WHERE r.since = 'yesterday' RETURN count(r) AS n"));
        run("MATCH ()-[r:TYPED {since: 2020}]->() SET r.since = 2021");

        run("CREATE (:End)-[:TYPED_EXISTING {since: 'yesterday'}]->(:End)");
        refused(
                "CREATE CONSTRAINT rel_type_existing FOR ()-[r:TYPED_EXISTING]-() REQUIRE r.since IS :: INTEGER",
                CREATION,
                "Unable to create Constraint\\(.*Relationship\\(\\d+\\) property `since` is of type `STRING`\\.");
        assertEquals(List.of(), names("rel_type_existing"));
    }

    @Test
    void relationshipEndpointLabel() throws Exception {
        schema(ktx -> {
            int type = ktx.tokenWrite().relationshipTypeGetOrCreateForName("ENDPOINT");
            ktx.schemaWrite()
                    .relationshipEndpointLabelConstraintCreate(
                            SchemaDescriptors.forRelationshipEndpointLabel(type),
                            "endpoint_start",
                            ktx.tokenWrite().labelGetOrCreateForName("Source"),
                            EndpointType.START);
        });
        schema(ktx -> {
            int type = ktx.tokenWrite().relationshipTypeGetOrCreateForName("ENDPOINT");
            ktx.schemaWrite()
                    .relationshipEndpointLabelConstraintCreate(
                            SchemaDescriptors.forRelationshipEndpointLabel(type),
                            "endpoint_end",
                            ktx.tokenWrite().labelGetOrCreateForName("Target"),
                            EndpointType.END);
        });
        assertEquals(List.of("endpoint_end", "endpoint_start"), names("endpoint_"));
        run("CREATE (:Source {name: 's'})-[:ENDPOINT]->(:Target {name: 't'})");

        String start =
                "Relationship\\(\\d+\\) with type ENDPOINT requires its start Node\\(\\d+\\) to have label Source";
        String end = "Relationship\\(\\d+\\) with type ENDPOINT requires its end Node\\(\\d+\\) to have label Target";
        refused("CREATE (:Other)-[:ENDPOINT]->(:Target)", VALIDATION, start);
        refused("CREATE (:Source)-[:ENDPOINT]->(:Other)", VALIDATION, end);
        refused("MATCH (s:Source {name: 's'}) REMOVE s:Source", VALIDATION, start);
        refused("MATCH (t:Target {name: 't'}) REMOVE t:Target", VALIDATION, end);
        assertEquals(1, count("MATCH ()-[r:ENDPOINT]->() RETURN count(r) AS n"));
        // A label added in the same transaction counts; another relationship type is not concerned.
        run("CREATE (s:Other)-[:ENDPOINT]->(:Target) SET s:Source");
        run("CREATE (:Other)-[:UNCONSTRAINED]->(:Other)");
        run("MATCH (s:Source {name: 's'})-[r:ENDPOINT]->() DELETE r REMOVE s:Source");

        run("CREATE (:Other)-[:ENDPOINT_EXISTING]->(:Target)");
        var failure = schemaRefused(ktx -> {
            int type = ktx.tokenWrite().relationshipTypeGetOrCreateForName("ENDPOINT_EXISTING");
            ktx.schemaWrite()
                    .relationshipEndpointLabelConstraintCreate(
                            SchemaDescriptors.forRelationshipEndpointLabel(type),
                            "endpoint_existing",
                            ktx.tokenWrite().labelGetOrCreateForName("Source"),
                            EndpointType.START);
        });
        assertMatches(
                "Unable to create Constraint\\(.*Relationship\\(\\d+\\) with type ENDPOINT_EXISTING requires its start"
                        + " Node\\(\\d+\\) to have label Source",
                failure);
        assertEquals(List.of(), names("endpoint_existing"));
    }

    @Test
    void nodeLabelExistence() throws Exception {
        schema(ktx -> ktx.schemaWrite()
                .nodeLabelExistenceConstraintCreate(
                        SchemaDescriptors.forNodeLabelExistence(ktx.tokenWrite().labelGetOrCreateForName("Dependent")),
                        "label_existence",
                        ktx.tokenWrite().labelGetOrCreateForName("Required")));
        assertEquals(List.of("label_existence"), names("label_existence"));
        run("CREATE (:Dependent:Required {name: 'both'}), (:Plain {name: 'plain'})");

        String missing = "Node\\(\\d+\\) with label Dependent is required to have label Required";
        refused("CREATE (:Dependent)", VALIDATION, missing);
        refused("MATCH (n:Dependent {name: 'both'}) REMOVE n:Required", VALIDATION, missing);
        refused("MATCH (n:Plain {name: 'plain'}) SET n:Dependent", VALIDATION, missing);
        assertEquals(1, count("MATCH (n:Dependent) RETURN count(n) AS n"));
        run("MATCH (n:Plain {name: 'plain'}) SET n:Dependent:Required");
        run("MATCH (n:Dependent {name: 'both'}) REMOVE n:Dependent, n:Required");

        run("CREATE (:DependentExisting)");
        var failure = schemaRefused(ktx -> ktx.schemaWrite()
                .nodeLabelExistenceConstraintCreate(
                        SchemaDescriptors.forNodeLabelExistence(
                                ktx.tokenWrite().labelGetOrCreateForName("DependentExisting")),
                        "label_existence_existing",
                        ktx.tokenWrite().labelGetOrCreateForName("Required")));
        assertMatches(
                "Unable to create Constraint\\(.*Node\\(\\d+\\) with label DependentExisting is required to have label"
                        + " Required",
                failure);
        assertEquals(List.of(), names("label_existence_existing"));
    }

    private void run(String cypher) {
        try (var session = driver.session()) {
            session.run(cypher).consume();
        }
    }

    private long count(String cypher) {
        try (var session = driver.session()) {
            return session.run(cypher).single().get("n").asLong();
        }
    }

    private String constraintType(String name) {
        try (var session = driver.session()) {
            return session.run(
                            "SHOW CONSTRAINTS YIELD name, type WHERE name = $name RETURN type",
                            java.util.Map.of("name", name))
                    .single()
                    .get("type")
                    .asString();
        }
    }

    private List<String> names(String prefix) {
        try (var session = driver.session()) {
            return session.run(
                            "SHOW CONSTRAINTS YIELD name WHERE name STARTS WITH $prefix RETURN name ORDER BY name",
                            java.util.Map.of("prefix", prefix))
                    .list(row -> row.get("name").asString());
        }
    }

    /** The client's refusal of {@code cypher}: its status code, and a message Neo4j's pattern matches in full. */
    private void refused(String cypher, String code, String message) {
        var refusal = assertThrows(Neo4jException.class, () -> run(cypher), cypher);
        assertEquals(code, refusal.code(), cypher + ": " + refusal.getMessage());
        assertMatches(message, refusal.getMessage());
    }

    private static void assertMatches(String pattern, String actual) {
        assertTrue(
                Pattern.compile(pattern + "(\\. Note that only the first found violation is shown\\.)?", Pattern.DOTALL)
                        .matcher(String.valueOf(actual))
                        .matches(),
                "expected /" + pattern + "/ but was: " + actual);
    }

    @FunctionalInterface
    private interface SchemaWork {
        void apply(KernelTransaction ktx) throws Exception;
    }

    /** Runs {@code work} in a committed kernel transaction on the default database. */
    private void schema(SchemaWork work) throws Exception {
        var api = (GraphDatabaseAPI) neo4j.defaultDatabaseService();
        try (var tx = api.beginTransaction(KernelTransaction.Type.EXPLICIT, LoginContext.AUTH_DISABLED)) {
            work.apply(tx.kernelTransaction());
            tx.commit();
        }
    }

    /**
     * The message of the constraint-creation failure {@code work} ends with, wherever in its transaction it is
     * raised, as {@code getUserMessage} words it: with token names, not ids.
     */
    private String schemaRefused(SchemaWork work) throws Exception {
        var failure = assertThrows(Exception.class, () -> schema(work));
        for (Throwable cause = failure; cause != null; cause = cause.getCause())
            if (cause instanceof CreateConstraintFailureException creation) {
                var api = (GraphDatabaseAPI) neo4j.defaultDatabaseService();
                try (var tx = api.beginTransaction(KernelTransaction.Type.EXPLICIT, LoginContext.AUTH_DISABLED)) {
                    return creation.getUserMessage(tx.kernelTransaction().tokenRead());
                }
            }
        throw new AssertionError("no constraint-creation failure", failure);
    }
}
