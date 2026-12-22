/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.dozerdb.querylog.adapter;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;
import org.neo4j.gqlstatus.ErrorClassification;
import org.neo4j.gqlstatus.ErrorGqlStatusObject;

/**
 * Copies the GQL status object Neo4j reports with a failure into the {@code errorInfo} tree of the JSON entry, as the
 * manual shows it: {@code GQLSTATUS}, {@code statusDescription}, {@code classification} (left out when Neo4j has
 * none), {@code position} with {@code column}, {@code offset} and {@code line} (left out when the failure has no
 * position), and {@code cause}, the same tree for the nested status object, as deep as Neo4j nests it. The result is
 * plain maps and strings, so the entry model never sees a Neo4j type. The position is read from the diagnostic record
 * because the status object exposes it nowhere else.
 *
 * <p>Under {@code db.logs.query.obfuscate_errors} the status description of every level of the tree is the obfuscated
 * one ({@link ObfuscatedErrorDescriptions}), since the message part of a description can embed a data value; the code,
 * the classification and the position carry none and stay. For a statement that has no obfuscated view (refused in
 * parsing or semantic analysis) every level carries the standard description of its code instead, whatever the
 * settings ({@link #withStandardDescriptions}), since Neo4j's messages quote the statement.
 */
final class ErrorInfos {

    private ErrorInfos() {}

    static Map<String, Object> of(ErrorGqlStatusObject status, boolean obfuscated) {
        return of(status, obfuscated ? ObfuscatedErrorDescriptions::of : ErrorGqlStatusObject::statusDescription);
    }

    /** The tree with the condition and sub-condition of each level's code as its description, and no message. */
    static Map<String, Object> withStandardDescriptions(ErrorGqlStatusObject status) {
        return of(status, level -> ObfuscatedErrorDescriptions.standardDescription(level.gqlStatus()));
    }

    /**
     * The position of the failure as {@code (line 1, column 18, offset 17)}, from the outermost level of the tree that
     * carries one; {@code null} when none does.
     */
    static String positionOf(ErrorGqlStatusObject status) {
        for (ErrorGqlStatusObject level = status;
                level != null;
                level = level.cause().orElse(null)) {
            Map<String, Object> at = position(level);
            if (at != null) {
                return "(line " + at.get("line") + ", column " + at.get("column") + ", offset " + at.get("offset")
                        + ")";
            }
        }
        return null;
    }

    private static Map<String, Object> of(
            ErrorGqlStatusObject status, Function<ErrorGqlStatusObject, String> description) {
        if (status == null) {
            return null;
        }
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("GQLSTATUS", status.gqlStatus());
        info.put("statusDescription", description.apply(status));
        ErrorClassification classification = status.getClassification();
        if (classification != null && classification != ErrorClassification.UNKNOWN) {
            info.put("classification", classification.name());
        }
        Map<String, Object> position = position(status);
        if (position != null) {
            info.put("position", position);
        }
        status.cause().map(cause -> of(cause, description)).ifPresent(cause -> info.put("cause", cause));
        return info;
    }

    /** The position of one level, {@code column}, {@code offset} and {@code line} in that order, or {@code null}. */
    private static Map<String, Object> position(ErrorGqlStatusObject status) {
        // LTS 5.26: Neo4jDiagnosticRecordProperty does not exist on 5.26 (checked at 5.26.35); "_position" is
        // the literal key DiagnosticRecord.java writes there.
        Object position = status.diagnosticRecord().get("_position");
        if (position instanceof Map<?, ?> at) {
            Map<String, Object> ordered = new LinkedHashMap<>();
            ordered.put("column", at.get("column"));
            ordered.put("offset", at.get("offset"));
            ordered.put("line", at.get("line"));
            return ordered;
        }
        return null;
    }
}
