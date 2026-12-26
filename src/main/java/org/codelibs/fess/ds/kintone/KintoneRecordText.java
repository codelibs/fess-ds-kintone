/*
 * Copyright 2012-2025 CodeLibs Project and the Others.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific language
 * governing permissions and limitations under the License.
 */
package org.codelibs.fess.ds.kintone;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;

/** Turns the fields of a record, as the REST API returns them, into text. */
public final class KintoneRecordText {

    private static final Pattern LINE_END = Pattern.compile("(?i)<br\\s*/?>|</(div|p|li|tr|td|th|h[1-6]|blockquote|pre)>");

    private static final Pattern TAG = Pattern.compile("<[^>]*>");

    private static final Pattern ENTITY = Pattern.compile("&(#\\d{1,7}|#[xX][0-9a-fA-F]{1,6}|amp|lt|gt|quot|apos|nbsp);");

    private KintoneRecordText() {
        // utility class
    }

    /**
     * Returns the text of every field of a record which is not left out, one value per line.
     *
     * @param record the record
     * @param excluded the codes of the fields to leave out, at the top level and inside tables
     * @return the text
     */
    public static String content(final JsonNode record, final Set<String> excluded) {
        final List<String> lines = new ArrayList<>();
        record.properties().forEach(entry -> {
            if (!excluded.contains(entry.getKey())) {
                append(entry.getValue(), excluded, lines);
            }
        });
        return String.join("\n", lines);
    }

    /**
     * Returns the text of one field.
     *
     * @param field the field, with its type and value
     * @return the text, empty for a field without a value
     */
    public static String value(final JsonNode field) {
        final List<String> lines = new ArrayList<>();
        append(field, Set.of(), lines);
        return String.join("\n", lines);
    }

    private static void append(final JsonNode field, final Set<String> excluded, final List<String> lines) {
        final String type = field.path("type").asText();
        final JsonNode value = field.path("value");
        if ("__ID__".equals(type) || "__REVISION__".equals(type)) {
            return;
        }
        if ("SUBTABLE".equals(type)) {
            value.forEach(row -> {
                final String text = content(row.path("value"), excluded);
                if (!text.isEmpty()) {
                    lines.add(text);
                }
            });
            return;
        }
        final String text;
        if (value.isArray()) {
            final List<String> items = new ArrayList<>();
            value.forEach(item -> items.add(name(item)));
            text = String.join(", ", items);
        } else if ("RICH_TEXT".equals(type)) {
            text = toPlainText(value.asText(""));
        } else {
            text = name(value);
        }
        if (!text.isBlank()) {
            lines.add(text);
        }
    }

    /** A value, or what a user, an organization, a group or a file is called. */
    private static String name(final JsonNode value) {
        if (value.isNull()) {
            return "";
        }
        return value.isObject() ? value.path("name").asText("") : value.asText("");
    }

    private static String toPlainText(final String html) {
        final String text = TAG.matcher(LINE_END.matcher(html).replaceAll("\n")).replaceAll("");
        return ENTITY.matcher(text).replaceAll(match -> Matcher.quoteReplacement(decode(match.group(1)))).strip();
    }

    private static String decode(final String entity) {
        return switch (entity) {
        case "amp" -> "&";
        case "lt" -> "<";
        case "gt" -> ">";
        case "quot" -> "\"";
        case "apos" -> "'";
        case "nbsp" -> " ";
        default -> {
            final boolean hex = entity.charAt(1) == 'x' || entity.charAt(1) == 'X';
            final int codePoint = Integer.parseInt(entity.substring(hex ? 2 : 1), hex ? 16 : 10);
            yield Character.isValidCodePoint(codePoint) ? Character.toString(codePoint) : "";
        }
        };
    }
}
