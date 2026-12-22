/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.dozerdb.querylog.entry;

import java.util.Map;

/**
 * What the four renderers share: a field the entry does not carry leaves its plain segment empty and its JSON key
 * out, never the text {@code null} and never a {@code null} value.
 */
final class Rendering {

    private Rendering() {}

    /** Puts the key when the entry carries the value; Log4j would write {@code "key":null} for a null one. */
    static void putIfPresent(Map<String, Object> fields, String key, Object value) {
        if (value != null) {
            fields.put(key, value);
        }
    }

    /**
     * A user name as the log shows it. A name an identity provider supplied may hold a C1 control or DEL, the line
     * or paragraph separator (U+2028, U+2029) or a bidirectional control (U+061C, U+200E, U+200F, U+202A to U+202E,
     * U+2066 to U+2069); each is written as {@code \}{@code uXXXX}, so the name cannot split or reorder the line
     * for a reader that honours them. Every other character is written as it is. The security log escapes the same
     * characters ({@code org.dozerdb.security.OperatorText} in the core module, which this module does not depend on
     * at run time); a test of this module compares the two.
     */
    static String name(String name) {
        if (name == null || name.chars().noneMatch(Rendering::changesLine)) return name;
        var shown = new StringBuilder(name.length() + 16);
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (changesLine(c)) shown.append(String.format("\\u%04x", (int) c));
            else shown.append(c);
        }
        return shown.toString();
    }

    private static boolean changesLine(int c) {
        return (c >= 0x7F && c <= 0x9F)
                || c == 0x2028
                || c == 0x2029
                || c == 0x061C
                || c == 0x200E
                || c == 0x200F
                || (c >= 0x202A && c <= 0x202E)
                || (c >= 0x2066 && c <= 0x2069);
    }

    /** Appends the segment's text, or nothing for a field the entry does not carry. */
    static void appendText(StringBuilder line, String text) {
        if (text != null) {
            line.append(text);
        }
    }
}
