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

/**
 * Text an operator reads: a log line, in any layout.
 *
 * <p>A name an identity provider supplied may hold characters that are ordinary data and still change how a line
 * reads: a C1 control (NEL, U+0085, among them) or DEL, the line or paragraph separator (U+2028, U+2029), or a
 * bidirectional control (U+061C, U+200E, U+200F, U+202A to U+202E, U+2066 to U+2069). A reader that honours them
 * would see one line as two, or its parts in another order. Each is written as {@code \}{@code uXXXX} instead.
 * Other characters are left alone, the zero-width joiners that names in several scripts need among them, and so is
 * what Neo4j itself puts in a line (the line breaks of a query text, for one).
 */
public final class OperatorText {
    private OperatorText() {}

    /**
     * Whether {@code c} is one of the characters this class escapes. The query log module has its own copy of this
     * list ({@code org.dozerdb.querylog.entry.Rendering}); a test there fails when the two differ.
     */
    public static boolean changesLine(int c) {
        return (c >= 0x7F && c <= 0x9F)
                || c == 0x2028
                || c == 0x2029
                || c == 0x061C
                || c == 0x200E
                || c == 0x200F
                || (c >= 0x202A && c <= 0x202E)
                || (c >= 0x2066 && c <= 0x2069);
    }

    /** {@code text} with each such character written as its escape; the same text when it holds none. */
    public static String escape(String text) {
        if (text == null || text.chars().noneMatch(OperatorText::changesLine)) return text;
        var out = new StringBuilder(text.length() + 16);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (changesLine(c)) out.append(String.format("\\u%04x", (int) c));
            else out.append(c);
        }
        return out.toString();
    }

    /** An argument of a formatted line: text is escaped, anything else is passed on as it is. */
    static Object[] escape(Object[] arguments) {
        if (arguments == null) return null;
        var shown = arguments.clone();
        for (int i = 0; i < shown.length; i++) if (shown[i] instanceof String text) shown[i] = escape(text);
        return shown;
    }
}
