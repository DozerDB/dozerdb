/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.neo4j.kernel.impl.database;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.dozerdb.security.SecurityLogFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.driver.*;
import org.neo4j.harness.DozerDbBuilders;

class NativeGraphEnforcementIntegrationTest {
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"legacy", "slotted"})
    void scansCountsDegreesAndEndpointsRespectTheSameScopedVisibility(String runtime) {
        String prefix = "CYPHER runtime=" + runtime + " ";
        try (var f = new Fixture()) {
            f.graph("CREATE (a:Visible {name:'a', secret:11}), (b:Visible {name:'b', secret:22}),"
                    + " (c:Visible:Hidden {name:'c', secret:33}), (d:Other {name:'d', secret:44}),"
                    + " (a)-[:LINK {name:'ab', secret:111}]->(b), (a)-[:LINK {name:'ac'}]->(c),"
                    + " (a)-[:LINK {name:'ad'}]->(d), (a)-[:BLOCKED {name:'blocked'}]->(b)");
            f.policy(
                    "GRANT MATCH {*} ON GRAPH neo4j TO scoped",
                    "DENY TRAVERSE ON GRAPH neo4j NODES Hidden, Other TO scoped",
                    "DENY TRAVERSE ON GRAPH neo4j RELATIONSHIPS BLOCKED TO scoped",
                    "DENY READ {secret} ON GRAPH neo4j TO scoped");
            try (var user = f.user();
                    var graph = user.session(SessionConfig.forDatabase("neo4j"))) {
                assertEquals(
                        List.of("a", "b"),
                        graph.run(prefix + "MATCH (n) RETURN n.name AS name ORDER BY name")
                                .list(r -> r.get("name").asString()));
                var labelScan = graph.run(
                        prefix + "PROFILE MATCH (n:Visible) USING SCAN n:Visible RETURN n.name AS name ORDER BY name");
                assertEquals(
                        List.of("a", "b"), labelScan.list(r -> r.get("name").asString()));
                var labelPlan = labelScan.consume().profile();
                assertTrue(planContains(labelPlan, "NodeByLabelScan"));
                assertRuntime(labelPlan, runtime);
                var typeScan = graph.run(prefix + "PROFILE MATCH ()-[r:LINK]->() RETURN r.name AS name");
                assertEquals(List.of("ab"), typeScan.list(r -> r.get("name").asString()));
                assertTrue(planContains(typeScan.consume().profile(), "RelationshipTypeScan"));
                for (String query :
                        List.of("MATCH (n) RETURN count(n) AS count", "MATCH (n:Visible) RETURN count(n) AS count"))
                    assertEquals(
                            2, graph.run(prefix + query).single().get("count").asInt(), query);
                for (String query : List.of(
                        "MATCH ()-[r]->() RETURN count(r) AS count",
                        "MATCH ()-[r:LINK]->() RETURN count(r) AS count",
                        "MATCH (:Visible)-[r:LINK]->() RETURN count(r) AS count",
                        "MATCH ()-[r:LINK]->(:Visible) RETURN count(r) AS count",
                        "MATCH (:Visible)-[r:LINK]->(:Visible) RETURN count(r) AS count"))
                    assertEquals(
                            1, graph.run(prefix + query).single().get("count").asInt(), query);
                var row = graph.run(prefix + "MATCH (n:Visible {name:'a'}) RETURN COUNT { (n)-->() } AS degree, "
                                + "COUNT { (n)-[:LINK]->() } AS typedDegree, n AS entity, properties(n) AS properties")
                        .single();
                assertEquals(1, row.get("degree").asInt());
                assertEquals(1, row.get("typedDegree").asInt());
                assertEquals(Map.of("name", "a"), row.get("entity").asNode().asMap());
                assertEquals(Map.of("name", "a"), row.get("properties").asMap());
                var rel = graph.run(prefix + "MATCH (a)-[r]->(b) RETURN a.name AS start, b.name AS end, r AS entity")
                        .single();
                assertEquals("a", rel.get("start").asString());
                assertEquals("b", rel.get("end").asString());
                assertEquals(
                        Map.of("name", "ab"), rel.get("entity").asRelationship().asMap());
                // Isolate each sentinel: type restrictions alone and node restrictions alone.
                f.policy("REVOKE DENY TRAVERSE ON GRAPH neo4j NODES Hidden, Other FROM scoped");
                assertEquals(
                        3,
                        graph.run(prefix + "MATCH ()-[r]->() RETURN count(r) AS count")
                                .single()
                                .get("count")
                                .asInt());
                f.policy(
                        "DENY TRAVERSE ON GRAPH neo4j NODES Hidden, Other TO scoped",
                        "REVOKE DENY TRAVERSE ON GRAPH neo4j RELATIONSHIPS BLOCKED FROM scoped");
                assertEquals(
                        2,
                        graph.run(prefix + "MATCH ()-[r]->() RETURN count(r) AS count")
                                .single()
                                .get("count")
                                .asInt());
                // More than 50 relationships exercises the record engine's dense-node degree path.
                f.graph(
                        "MATCH (a:Visible {name:'a'}) UNWIND range(1,100) AS value CREATE (a)-[:LINK]->(:Visible {name:'dense'+value})");
                var dense = graph.run(
                                prefix
                                        + "MATCH (n:Visible {name:'a'}) RETURN COUNT { (n)-->() } AS degree, COUNT { (n)-[:LINK]->() } AS typedDegree")
                        .single();
                assertEquals(102, dense.get("degree").asInt());
                assertEquals(101, dense.get("typedDegree").asInt());
                f.policy(
                        "REVOKE DENY TRAVERSE ON GRAPH neo4j NODES Hidden, Other FROM scoped",
                        "DENY TRAVERSE ON GRAPH neo4j RELATIONSHIPS BLOCKED TO scoped");
                assertEquals(
                        103,
                        graph.run(prefix + "MATCH (n:Visible {name:'a'}) RETURN COUNT { (n)-->() } AS degree")
                                .single()
                                .get("degree")
                                .asInt());
            }
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"legacy", "slotted"})
    void propertySpecificMatchDeniesHideValuesWhileWildcardMatchDeniesHideEntities(String runtime) {
        String prefix = "CYPHER runtime=" + runtime + " ";
        try (var f = new Fixture()) {
            f.graph("CREATE (a:Visible {value:10, secret:11, `*`:12}),"
                    + " (b:Visible {value:20, secret:21, `*`:22}),"
                    + " (a)-[:LINK {value:100, secret:101, `*`:102}]->(b)");
            f.graph("CREATE INDEX node_value FOR (n:Visible) ON (n.value)");
            f.graph("CREATE INDEX relationship_value FOR ()-[r:LINK]-() ON (r.value)");
            f.graph("CALL db.awaitIndexes()");
            f.policy("GRANT MATCH {*} ON GRAPH neo4j TO scoped", "DENY MATCH {secret, `*`} ON GRAPH neo4j TO scoped");
            try (var user = f.user();
                    var graph = user.session(SessionConfig.forDatabase("neo4j"))) {
                for (String query : List.of(
                        "MATCH (n) RETURN n.value AS value, n.secret AS secret, n.`*` AS literalStar ORDER BY value",
                        "MATCH (n:Visible) USING INDEX n:Visible(value) WHERE n.value >= 0 "
                                + "RETURN n.value AS value, n.secret AS secret, n.`*` AS literalStar ORDER BY value")) {
                    var result = graph.run(prefix + "PROFILE " + query);
                    var rows = result.list();
                    assertEquals(
                            List.of(10, 20),
                            rows.stream().map(r -> r.get("value").asInt()).toList());
                    assertTrue(rows.stream()
                            .allMatch(r -> r.get("secret").isNull()
                                    && r.get("literalStar").isNull()));
                    var plan = result.consume().profile();
                    assertRuntime(plan, runtime);
                    assertTrue(planContains(plan, query.contains("USING INDEX") ? "NodeIndexSeek" : "AllNodesScan"));
                }
                for (String query : List.of(
                        "MATCH ()-[r]->() RETURN r.value AS value, r.secret AS secret, r.`*` AS literalStar",
                        "MATCH ()-[r:LINK]->() USING INDEX r:LINK(value) WHERE r.value >= 0 "
                                + "RETURN r.value AS value, r.secret AS secret, r.`*` AS literalStar")) {
                    var result = graph.run(prefix + "PROFILE " + query);
                    var row = result.single();
                    assertEquals(100, row.get("value").asInt());
                    assertTrue(row.get("secret").isNull());
                    assertTrue(row.get("literalStar").isNull());
                    var plan = result.consume().profile();
                    assertRuntime(plan, runtime);
                    assertTrue(planContains(
                            plan, query.contains("USING INDEX") ? "RelationshipIndexSeek" : "AllRelationshipsScan"));
                }
                assertEquals(
                        2,
                        graph.run(prefix + "MATCH (n) RETURN count(n) AS count")
                                .single()
                                .get("count")
                                .asInt());
                assertEquals(
                        1,
                        graph.run(prefix + "MATCH ()-[r]->() RETURN count(r) AS count")
                                .single()
                                .get("count")
                                .asInt());
                // A partial MATCH grant still supplies traversal for both entity kinds.
                f.policy(
                        "REVOKE GRANT MATCH {*} ON GRAPH neo4j FROM scoped",
                        "GRANT MATCH {value} ON GRAPH neo4j TO scoped");
                assertEquals(
                        2,
                        graph.run(prefix + "MATCH (n) RETURN count(n) AS count")
                                .single()
                                .get("count")
                                .asInt());
                assertEquals(
                        1,
                        graph.run(prefix + "MATCH ()-[r]->() RETURN count(r) AS count")
                                .single()
                                .get("count")
                                .asInt());
                f.policy("DENY MATCH {*} ON GRAPH neo4j RELATIONSHIPS LINK TO scoped");
                assertEquals(
                        0,
                        graph.run(prefix + "MATCH ()-[r]->() RETURN count(r) AS count")
                                .single()
                                .get("count")
                                .asInt());
                assertEquals(
                        2,
                        graph.run(prefix + "MATCH (n) RETURN count(n) AS count")
                                .single()
                                .get("count")
                                .asInt());
                f.policy(
                        "REVOKE DENY MATCH {*} ON GRAPH neo4j RELATIONSHIPS LINK FROM scoped",
                        "DENY MATCH {*} ON GRAPH neo4j NODES Visible TO scoped");
                assertEquals(
                        0,
                        graph.run(prefix + "MATCH (n) RETURN count(n) AS count")
                                .single()
                                .get("count")
                                .asInt());
                assertEquals(
                        0,
                        graph.run(prefix + "MATCH ()-[r]->() RETURN count(r) AS count")
                                .single()
                                .get("count")
                                .asInt());
            }
        }
    }

    @Test
    void unlabeledCreateRequiresWildcardCreateWithoutCrashing() {
        try (var f = new Fixture()) {
            f.policy("GRANT CREATE ON GRAPH neo4j NODES * TO scoped");
            try (var user = f.user();
                    var graph = user.session(SessionConfig.forDatabase("neo4j"))) {
                assertEquals(
                        1, graph.run("CREATE (n) RETURN n").consume().counters().nodesCreated());
                f.policy("DENY CREATE ON GRAPH neo4j NODES * TO scoped");
                var error = assertThrows(
                        org.neo4j.driver.exceptions.ClientException.class,
                        () -> graph.run("CREATE (n) RETURN n").consume());
                assertEquals("Neo.ClientError.Security.Forbidden", error.code());
            }
            try (var graph = f.admin.session(SessionConfig.forDatabase("neo4j"))) {
                assertEquals(
                        1,
                        graph.run("MATCH (n) RETURN count(n) AS count")
                                .single()
                                .get("count")
                                .asInt());
            }
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"legacy", "slotted"})
    void indexSeeksScansAndReturnedValuesFilterNodesPropertiesAndRelationshipEndpoints(String runtime) {
        String prefix = "CYPHER runtime=" + runtime + " ";
        try (var f = new Fixture()) {
            f.graph("CREATE (a:Visible {value:10, secret:'a'}), (b:Visible:Masked {value:20, secret:'b'}),"
                    + " (c:Visible:Hidden {value:30, secret:'c'}), (d:Other {value:40, secret:'d'}),"
                    + " (a)-[:LINK {value:100, secret:'ab'}]->(b), (a)-[:LINK {value:200, secret:'ac'}]->(c)");
            f.graph("CREATE INDEX node_value FOR (n:Visible) ON (n.value)");
            f.graph("CREATE INDEX node_secret FOR (n:Visible) ON (n.secret)");
            f.graph("CREATE INDEX node_composite FOR (n:Visible) ON (n.value, n.secret)");
            f.graph("CREATE INDEX relationship_value FOR ()-[r:LINK]-() ON (r.value)");
            f.graph("CALL db.awaitIndexes()");
            f.policy(
                    "GRANT MATCH {*} ON GRAPH neo4j NODES Visible TO scoped",
                    "GRANT MATCH {*} ON GRAPH neo4j RELATIONSHIPS LINK TO scoped",
                    "DENY TRAVERSE ON GRAPH neo4j NODES Hidden TO scoped",
                    "DENY READ {secret} ON GRAPH neo4j NODES Masked TO scoped",
                    "DENY READ {secret} ON GRAPH neo4j RELATIONSHIPS LINK TO scoped");
            try (var user = f.user();
                    var graph = user.session(SessionConfig.forDatabase("neo4j"))) {
                for (String predicate : List.of("n.value >= 0", "n.value IS NOT NULL")) {
                    var result = graph.run(prefix + "PROFILE MATCH (n:Visible) USING INDEX n:Visible(value) WHERE "
                            + predicate + " RETURN n.value AS value ORDER BY value");
                    assertEquals(
                            List.of(10, 20), result.list(r -> r.get("value").asInt()));
                    var plan = result.consume().profile();
                    assertRuntime(plan, runtime);
                    assertTrue(planContains(plan, "NodeIndex"), plan.toString());
                    assertTrue(plan.toString().contains("cache[n.value]"), plan.toString());
                }
                var seek = graph.run(
                        prefix
                                + "PROFILE MATCH (n:Visible) USING INDEX n:Visible(value) WHERE n.value = $value RETURN n.value AS value",
                        Map.of("value", 20));
                assertEquals(20, seek.single().get("value").asInt());
                assertTrue(planContains(seek.consume().profile(), "NodeIndexSeek"));
                for (String query : List.of(
                        "MATCH (n:Visible) USING INDEX n:Visible(secret) WHERE n.secret >= '' RETURN n.value AS value ORDER BY value",
                        "MATCH (n:Visible) USING INDEX n:Visible(value, secret) WHERE n.value >= 0 AND n.secret IS NOT NULL RETURN n.value AS value ORDER BY value")) {
                    var result = graph.run(prefix + "PROFILE " + query);
                    assertEquals(List.of(10), result.list(r -> r.get("value").asInt()));
                    assertTrue(planContains(result.consume().profile(), "NodeIndex"));
                }
                var rels = graph.run(
                        prefix
                                + "PROFILE MATCH ()-[r:LINK]->() USING INDEX r:LINK(value) WHERE r.value >= 0 RETURN r.value AS value, r.secret AS secret ORDER BY value");
                var rows = rels.list();
                assertEquals(1, rows.size());
                assertEquals(100, rows.getFirst().get("value").asInt());
                assertTrue(rows.getFirst().get("secret").isNull());
                assertTrue(planContains(rels.consume().profile(), "RelationshipIndex"));
            }
        }
    }

    private static void assertRuntime(org.neo4j.driver.summary.Plan plan, String requested) {
        // On this pin, "interpreted" is an alias for slotted; "legacy" selects the actual interpreted runtime.
        String expected = requested.equals("legacy") ? "INTERPRETED" : "SLOTTED";
        assertEquals(
                expected,
                plan.arguments().get("runtime").asString().toUpperCase(java.util.Locale.ROOT),
                plan.toString());
    }

    private static boolean planContains(org.neo4j.driver.summary.Plan plan, String operator) {
        return plan.operatorType().contains(operator)
                || plan.children().stream().anyMatch(child -> planContains(child, operator));
    }

    @Test
    void cachedPlansBindEachPrincipalAndEachCommittedPolicyRevision() {
        try (var f = new Fixture()) {
            f.graph("CREATE (:Visible {value:10}), (:Visible:Hidden {value:20})");
            f.graph("CREATE INDEX value_index FOR (n:Visible) ON (n.value)");
            f.graph("CALL db.awaitIndexes()");
            f.policy("GRANT MATCH {*} ON GRAPH neo4j TO scoped", "DENY TRAVERSE ON GRAPH neo4j NODES Hidden TO scoped");
            var statistics = ((org.neo4j.kernel.internal.GraphDatabaseAPI) f.server.defaultDatabaseService())
                    .getDependencyResolver()
                    .resolveDependency(org.neo4j.kernel.impl.query.QueryCacheStatistics.class);
            String query =
                    "MATCH (n:Visible) USING INDEX n:Visible(value) WHERE n.value >= $floor RETURN n.value AS value ORDER BY value";
            try (var adminGraph = f.admin.session(SessionConfig.forDatabase("neo4j"));
                    var user = f.user();
                    var userGraph = user.session(SessionConfig.forDatabase("neo4j"))) {
                assertEquals(
                        List.of(10, 20),
                        adminGraph
                                .run(query, Map.of("floor", 0))
                                .list(r -> r.get("value").asInt()));
                long hits =
                        statistics.metricsPerCacheKind().get("executable_query").getHits();
                assertEquals(
                        List.of(10),
                        userGraph
                                .run(query, Map.of("floor", 0))
                                .list(r -> r.get("value").asInt()));
                assertTrue(
                        statistics.metricsPerCacheKind().get("executable_query").getHits() > hits,
                        "Restricted execution must actually reuse the executable query cache");
                f.policy("REVOKE DENY TRAVERSE ON GRAPH neo4j NODES Hidden FROM scoped");
                assertEquals(
                        List.of(10, 20),
                        userGraph
                                .run(query, Map.of("floor", 0))
                                .list(r -> r.get("value").asInt()));
                f.policy("DENY READ {value} ON GRAPH neo4j NODES Hidden TO scoped");
                assertEquals(
                        List.of(10),
                        userGraph
                                .run(query, Map.of("floor", 0))
                                .list(r -> r.get("value").asInt()));
                assertEquals(
                        List.of(10, 20),
                        adminGraph
                                .run(query, Map.of("floor", 0))
                                .list(r -> r.get("value").asInt()));
            }
        }
    }

    @Test
    void transactionStateShowsAuthorizedOwnValuesWithoutRevealingHiddenStoredData() {
        try (var f = new Fixture()) {
            f.graph("CREATE (a:Visible:Masked {name:'a', secret:'stored-node-secret', value:1}),"
                    + " (b:Visible {name:'b', secret:'stored-public-secret', value:2}),"
                    + " (c:Hidden {name:'c', secret:'stored-endpoint-secret', value:3}),"
                    + " (a)-[:LINK {name:'ab', secret:'stored-rel-secret', value:10}]->(b),"
                    + " (a)-[:LINK {name:'ac', secret:'stored-hidden-rel-secret', value:20}]->(c)");
            f.graph("CREATE INDEX tx_value FOR (n:Visible) ON (n.value)");
            f.graph("CALL db.awaitIndexes()");
            f.policy(
                    "GRANT MATCH {*} ON GRAPH neo4j TO scoped",
                    "GRANT WRITE ON GRAPH neo4j TO scoped",
                    "DENY TRAVERSE ON GRAPH neo4j NODES Hidden TO scoped",
                    "DENY READ {secret} ON GRAPH neo4j NODES Masked TO scoped",
                    "DENY READ {secret} ON GRAPH neo4j RELATIONSHIPS LINK TO scoped");
            try (var user = f.user();
                    var graph = user.session(SessionConfig.forDatabase("neo4j"));
                    var tx = graph.beginTransaction()) {
                assertTrue(tx.run("MATCH (n:Visible {name:'a'}) SET n.value=11 RETURN n.secret AS secret")
                        .single()
                        .get("secret")
                        .isNull());
                assertTrue(
                        tx.run("MATCH (n:Visible {name:'a'}) REMOVE n:Masked RETURN n.secret AS secret")
                                .single()
                                .get("secret")
                                .isNull(),
                        "Removing a denial label must not expose a previously hidden stored value in the transaction");
                var index = tx.run(
                                "MATCH (n:Visible) USING INDEX n:Visible(value) WHERE n.value=11 RETURN n.secret AS secret")
                        .single();
                assertTrue(index.get("secret").isNull());
                assertEquals(
                        "supplied",
                        tx.run("MATCH (n:Visible {name:'a'}) SET n.secret='supplied' RETURN n.secret AS secret")
                                .single()
                                .get("secret")
                                .asString());
                assertTrue(tx.run("MATCH (a)-[r:LINK]->(b) SET r.value=12 RETURN r.secret AS secret")
                        .single()
                        .get("secret")
                        .isNull());
                assertEquals(
                        "supplied-rel",
                        tx.run("MATCH (a)-[r:LINK]->(b) SET r.secret='supplied-rel' RETURN r.secret AS secret")
                                .single()
                                .get("secret")
                                .asString());
                tx.run("CREATE (:Hidden {name:'own',secret:'supplied-own',value:99})")
                        .consume();
                assertEquals(
                        List.of("own"),
                        tx.run("MATCH (n:Hidden) RETURN n.name AS name ORDER BY name")
                                .list(r -> r.get("name").asString()));
                assertEquals(
                        3,
                        tx.run("MATCH (n) RETURN count(n) AS count")
                                .single()
                                .get("count")
                                .asInt());
                assertEquals(
                        1,
                        tx.run("MATCH ()-[r]->() RETURN count(r) AS count")
                                .single()
                                .get("count")
                                .asInt());
                assertEquals(
                        List.of("b"),
                        tx.run("MATCH (:Visible {name:'a'})-->(n) RETURN n.name AS name")
                                .list(r -> r.get("name").asString()));
                tx.rollback();
            }
            try (var user = f.user();
                    var graph = user.session(SessionConfig.forDatabase("neo4j"))) {
                assertEquals(
                        2,
                        graph.run("MATCH (n) RETURN count(n) AS count")
                                .single()
                                .get("count")
                                .asInt());
                assertTrue(graph.run("MATCH (n:Visible {name:'a'}) RETURN n.secret AS secret")
                        .single()
                        .get("secret")
                        .isNull());
                var created = graph.run(
                        "CREATE (n:Hidden {name:'committed-own',secret:'supplied-own',value:100}) RETURN n.secret AS secret");
                assertEquals("supplied-own", created.single().get("secret").asString());
                assertEquals(1, created.consume().counters().nodesCreated());
                assertTrue(graph.run("MATCH (n:Hidden) RETURN n").list().isEmpty());
                var updated = graph.run(
                        "MATCH (n:Visible {name:'a'}) SET n.secret='supplied-committed' RETURN n.secret AS secret");
                assertEquals(
                        "supplied-committed", updated.single().get("secret").asString());
                updated.consume();
                assertTrue(graph.run("MATCH (n:Visible {name:'a'}) RETURN n.secret AS secret")
                        .single()
                        .get("secret")
                        .isNull());
            }
        }
    }

    @Test
    void deniedGraphMutationsRollBackEveryEarlierEffectInTheTransaction() {
        try (var f = new Fixture()) {
            f.graph("CREATE (a:Visible {name:'a',value:1,secret:'one'}), (b:Visible {name:'b',value:2}),"
                    + " (:Visible:Protected {name:'protected',value:3}), (:TagSeed:Temporary),"
                    + " (a)-[:LINK {value:1}]->(b), (a)-[:BLOCKED {value:2}]->(b)");
            f.policy(
                    "GRANT MATCH {*} ON GRAPH neo4j TO scoped",
                    "GRANT WRITE ON GRAPH neo4j TO scoped",
                    "DENY CREATE ON GRAPH neo4j NODES Protected TO scoped",
                    "DENY CREATE ON GRAPH neo4j RELATIONSHIPS BLOCKED TO scoped",
                    "DENY DELETE ON GRAPH neo4j NODES Protected TO scoped",
                    "DENY DELETE ON GRAPH neo4j RELATIONSHIPS BLOCKED TO scoped",
                    "DENY SET PROPERTY {secret} ON GRAPH neo4j TO scoped",
                    "DENY SET PROPERTY {value} ON GRAPH neo4j NODES Protected TO scoped",
                    "DENY SET PROPERTY {value} ON GRAPH neo4j RELATIONSHIPS BLOCKED TO scoped",
                    "DENY SET LABEL Protected ON GRAPH neo4j TO scoped",
                    "DENY REMOVE LABEL Protected ON GRAPH neo4j TO scoped");
            var before = f.snapshot();
            try (var user = f.user();
                    var graph = user.session(SessionConfig.forDatabase("neo4j"))) {
                for (String forbidden : List.of(
                        "CREATE (:Visible:Protected {name:'forbidden'})",
                        "MATCH (a:Visible {name:'a'}), (b:Visible {name:'b'}) CREATE (a)-[:BLOCKED]->(b)",
                        "MATCH (n:Visible {name:'a'}) SET n.secret='forbidden'",
                        "MATCH (n:Visible {name:'a'}) REMOVE n.secret",
                        "MATCH (n:Visible {name:'a'}) SET n={name:'changed'}",
                        "MATCH (n:Protected) SET n.value=99",
                        "MATCH ()-[r:BLOCKED]->() SET r.value=99",
                        "MERGE (n:Visible {name:'a'}) ON MATCH SET n.secret='forbidden'",
                        "MERGE (n:Protected {name:'new'})",
                        "MATCH (n:Visible {name:'a'}) SET n:Protected",
                        "MATCH (n:Protected) REMOVE n:Protected",
                        "MATCH (n:Protected) DELETE n",
                        "MATCH ()-[r:BLOCKED]->() DELETE r")) {
                    try (var tx = graph.beginTransaction()) {
                        tx.run("CREATE (:Visible {name:'earlier-effect'})").consume();
                        var error = assertThrows(
                                org.neo4j.driver.exceptions.ClientException.class,
                                () -> tx.run(forbidden).consume(),
                                forbidden);
                        assertEquals("Neo.ClientError.Security.Forbidden", error.code(), forbidden);
                        assertThrows(org.neo4j.driver.exceptions.ClientException.class, tx::commit, forbidden);
                    }
                    assertEquals(before, f.snapshot(), forbidden);
                }
                graph.run("CREATE (:Visible {name:'created',value:8})").consume();
                graph.run("MERGE (n:Visible {name:'merged'}) ON CREATE SET n.value=9")
                        .consume();
                graph.run("MATCH (n:Visible {name:'a'}) SET n.value=4, n:Temporary REMOVE n:Temporary")
                        .consume();
                graph.run("MATCH (a:Visible {name:'a'}), (b:Visible {name:'b'}) CREATE (a)-[:LINK {value:5}]->(b)")
                        .consume();
                graph.run("MATCH ()-[r:LINK]->() SET r.value=6").consume();
                graph.run("MATCH ()-[r:LINK]->() DELETE r").consume();
                graph.run("MATCH (n:Visible {name:'created'}) DELETE n").consume();
                assertEquals(
                        4,
                        graph.run("MATCH (n:Visible {name:'a'}) RETURN n.value AS value")
                                .single()
                                .get("value")
                                .asInt());
                assertEquals(
                        9,
                        graph.run("MATCH (n:Visible {name:'merged'}) RETURN n.value AS value")
                                .single()
                                .get("value")
                                .asInt());
            }
        }
    }

    @Test
    void detachDeleteWithHiddenRelationshipsOrEndpointsCannotPartiallyDeleteTheGraph() {
        try (var f = new Fixture()) {
            f.graph("CREATE (a:Visible {name:'a'}), (b:Visible {name:'b'}), (c:Hidden {name:'c'}),"
                    + " (a)-[:LINK]->(b), (a)-[:LINK]->(c), (a)-[:BLOCKED]->(b)");
            f.policy(
                    "GRANT MATCH {*} ON GRAPH neo4j TO scoped",
                    "GRANT WRITE ON GRAPH neo4j TO scoped",
                    "DENY TRAVERSE ON GRAPH neo4j NODES Hidden TO scoped",
                    "DENY TRAVERSE ON GRAPH neo4j RELATIONSHIPS BLOCKED TO scoped");
            var before = f.snapshot();
            try (var user = f.user();
                    var graph = user.session(SessionConfig.forDatabase("neo4j"))) {
                for (int stage = 0; stage < 3; stage++) {
                    var error = assertThrows(
                            org.neo4j.driver.exceptions.ClientException.class,
                            () -> graph.run("MATCH (n:Visible {name:'a'}) DETACH DELETE n")
                                    .consume());
                    assertEquals("Neo.ClientError.Schema.ConstraintValidationFailed", error.code());
                    assertEquals(before, f.snapshot());
                    if (stage == 0) f.policy("REVOKE DENY TRAVERSE ON GRAPH neo4j NODES Hidden FROM scoped");
                    if (stage == 1)
                        f.policy(
                                "DENY TRAVERSE ON GRAPH neo4j NODES Hidden TO scoped",
                                "REVOKE DENY TRAVERSE ON GRAPH neo4j RELATIONSHIPS BLOCKED FROM scoped");
                }
                f.policy("REVOKE DENY TRAVERSE ON GRAPH neo4j NODES Hidden FROM scoped");
                var counters = graph.run("MATCH (n:Visible {name:'a'}) DETACH DELETE n")
                        .consume()
                        .counters();
                assertEquals(1, counters.nodesDeleted());
                assertEquals(3, counters.relationshipsDeleted());
            }
            try (var graph = f.admin.session(SessionConfig.forDatabase("neo4j"))) {
                assertEquals(
                        2,
                        graph.run("MATCH (n) RETURN count(n) AS count")
                                .single()
                                .get("count")
                                .asInt());
                assertEquals(
                        0,
                        graph.run("MATCH ()-[r]->() RETURN count(r) AS count")
                                .single()
                                .get("count")
                                .asInt());
            }
        }
    }

    @Test
    void graphScopesFollowTheAdmittedDatabaseAndHomeWithoutConferringNamesOrSchema() {
        try (var f = new Fixture()) {
            f.graph("CREATE (:Visible {value:1})");
            f.policy(
                    "CREATE DATABASE other",
                    "GRANT ACCESS ON DATABASE * TO scoped",
                    "GRANT MATCH {value} ON GRAPH neo4j NODES Visible TO scoped",
                    "GRANT MATCH {value} ON HOME GRAPH NODES Visible TO scoped",
                    "GRANT WRITE ON GRAPH neo4j TO scoped");
            try (var other = f.admin.session(SessionConfig.forDatabase("other"))) {
                other.run("CREATE (:Different {other:0}), (:Visible {value:2})").consume();
            }
            try (var user = f.user();
                    var named = user.session(SessionConfig.forDatabase("neo4j"));
                    var other = user.session(SessionConfig.forDatabase("other"))) {
                String query = "MATCH (n:Visible) RETURN n.value AS value";
                assertEquals(1, named.run(query).single().get("value").asInt());
                assertTrue(other.run(query).list().isEmpty());
                f.policy("ALTER USER worker SET HOME DATABASE other");
                assertEquals(2, other.run(query).single().get("value").asInt());
                assertEquals(1, named.run(query).single().get("value").asInt());
                f.policy("DENY READ {value} ON GRAPH other NODES Visible TO scoped");
                assertTrue(other.run(query).single().get("value").isNull());
                assertEquals(1, named.run(query).single().get("value").asInt());
                for (String forbidden : List.of(
                        "CREATE (:NewLabel)",
                        "CREATE (:Visible {newProperty:1})",
                        "MATCH (a:Visible) CREATE (a)-[:NEW_TYPE]->(a)",
                        "CREATE INDEX forbidden FOR (n:Visible) ON (n.value)")) {
                    var error = assertThrows(
                            org.neo4j.driver.exceptions.ClientException.class,
                            () -> named.run(forbidden).consume(),
                            forbidden);
                    assertEquals("Neo.ClientError.Security.Forbidden", error.code());
                }
                named.run("CREATE (:Visible {value:3})").consume();
                assertEquals(
                        2,
                        named.run("MATCH (n) RETURN count(n) AS count")
                                .single()
                                .get("count")
                                .asInt());
                var error = assertThrows(
                        org.neo4j.driver.exceptions.ClientException.class,
                        () -> other.run("CREATE (:Visible {value:4})").consume());
                assertEquals("Neo.ClientError.Security.Forbidden", error.code());
            }
        }
    }

    @Test
    void conditionalPoliciesAreExplicitlyRejectedWithoutChangingPolicyOrEvidence(@TempDir Path home) throws Exception {
        var log = SecurityLogFile.in(home.resolve("logs"));
        try (var f = new Fixture(log.configuration())) {
            f.policy("GRANT MATCH {*} ON GRAPH neo4j TO scoped");
            var privileges = f.system
                    .run("SHOW ROLE scoped PRIVILEGES YIELD * RETURN * ORDER BY action, segment")
                    .list();
            var evidence = policyEvidence(log);
            assertFalse(evidence.isEmpty());
            for (String version : List.of("5", "25")) {
                for (String command : List.of(
                        "GRANT MATCH {value} ON GRAPH neo4j FOR (n:Visible) WHERE n.value=1 TO scoped",
                        "DENY READ {value} ON GRAPH neo4j FOR (n:Visible) WHERE n.value=1 TO scoped",
                        "GRANT TRAVERSE ON GRAPH neo4j FOR (n:Visible) WHERE n.value=1 TO scoped")) {
                    var error = assertThrows(
                            org.neo4j.driver.exceptions.ClientException.class,
                            () -> f.system
                                    .run("CYPHER " + version + " " + command)
                                    .consume());
                    assertTrue(
                            error.getMessage().contains("Unsupported advanced privilege qualifier"),
                            error.getMessage());
                    assertEquals(
                            privileges,
                            f.system
                                    .run("SHOW ROLE scoped PRIVILEGES YIELD * RETURN * ORDER BY action, segment")
                                    .list());
                    assertEquals(evidence, policyEvidence(log));
                }
            }
        }
    }

    /** The identifier and policy revision of every committed policy change in the security log, in write order. */
    private static List<List<Object>> policyEvidence(SecurityLogFile log) throws Exception {
        return log.policyEvents().stream()
                .map(event -> List.of(event.get("eventId"), event.get("policyRevision")))
                .toList();
    }

    private static final class Fixture implements AutoCloseable {
        final org.neo4j.harness.Neo4j server;
        final Driver admin;
        final Session system;

        Fixture() {
            this(null);
        }

        /** @param logging the logging configuration of the server, or {@code null} for the default */
        Fixture(Path logging) {
            var builder = DozerDbBuilders.newInProcessBuilder()
                    .withDisabledServer()
                    .withConfig(GraphDatabaseSettings.auth_enabled, true);
            if (logging != null)
                builder = builder.withConfig(GraphDatabaseSettings.server_logging_config_path, logging);
            server = builder.build();
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var initial = bootstrap.session(SessionConfig.forDatabase("system"))) {
                initial.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'admin-password-123'")
                        .consume();
            }
            admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "admin-password-123"));
            system = admin.session(SessionConfig.forDatabase("system"));
            policy(
                    "CREATE USER worker SET PASSWORD 'worker-password-123' CHANGE NOT REQUIRED",
                    "CREATE ROLE scoped",
                    "GRANT ROLE scoped TO worker");
        }

        void policy(String... commands) {
            for (String command : commands) system.run(command).consume();
        }

        void graph(String command) {
            try (var session = admin.session(SessionConfig.forDatabase("neo4j"))) {
                session.run(command).consume();
            }
        }

        List<?> snapshot() {
            try (var graph = admin.session(SessionConfig.forDatabase("neo4j"))) {
                return List.of(
                        graph.run(
                                        "MATCH (n) RETURN elementId(n) AS id, labels(n) AS labels, properties(n) AS properties ORDER BY id")
                                .list(),
                        graph.run(
                                        "MATCH (a)-[r]->(b) RETURN elementId(r) AS id, elementId(a) AS start, elementId(b) AS end, type(r) AS type, properties(r) AS properties ORDER BY id")
                                .list());
            }
        }

        Driver user() {
            return GraphDatabase.driver(server.boltURI(), AuthTokens.basic("worker", "worker-password-123"));
        }

        @Override
        public void close() {
            system.close();
            admin.close();
            server.close();
        }
    }
}
