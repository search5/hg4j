/*
 * Copyright 2026 Andrew Lee
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.search5.hg4j.internal.config;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Interprets configuration values: booleans, integers, byte sizes and lists.
 *
 * @apiNote Every parse error is a {@link RepoFormatException} of kind {@link HgErrorKind#CONFIG} whose message reads
 *     {@code <section>.<name> is not ...}. When a key that the server reads is malformed, the request fails with this message.
 */
public final class ConfigValues {
    private static final Pattern INT = Pattern.compile("[+-]?[0-9]+(_[0-9]+)*");
    private static final Pattern BYTES = Pattern.compile("([+-]?(?:[0-9]+\\.?[0-9]*|\\.[0-9]+))\\s*(kb|mb|gb|k|m|g|b)?");

    private ConfigValues() {}

    /**
     * Parses a boolean: {@code 1 yes true on always} or {@code 0 no false off never}, case insensitive. Surrounding whitespace is not accepted.
     *
     * @param section the section name, used in the error message
     * @param name the setting name, used in the error message
     * @param raw the text to parse
     * @return the value
     * @throws RepoFormatException with kind {@code CONFIG} when the text is not a boolean
     */
    public static boolean parseBool(String section, String name, String raw) throws RepoFormatException {
        switch (raw.toLowerCase(Locale.ROOT)) {
            case "1", "yes", "true", "on", "always":
                return true;
            case "0", "no", "false", "off", "never":
                return false;
            default:
                throw error(section, name, "is not a boolean", raw);
        }
    }

    /**
     * Parses an integer: optional surrounding ASCII whitespace, optional sign, decimal digits and {@code _} between digits.
     *
     * @param section the section name, used in the error message
     * @param name the setting name, used in the error message
     * @param raw the text to parse
     * @return the value
     * @throws RepoFormatException with kind {@code CONFIG} when the text is not an integer or does not fit in 64 bits
     */
    public static long parseInt(String section, String name, String raw) throws RepoFormatException {
        String t = trimAscii(raw);
        if (INT.matcher(t).matches()) {
            try {
                return Long.parseLong(t.replace("_", ""));
            } catch (NumberFormatException tooBig) {
                // outside 64 bits: rejected below
            }
        }
        throw error(section, name, "is not a valid integer", raw);
    }

    /**
     * Parses a byte quantity: a number plus an optional unit {@code b k kb m mb g gb} (case insensitive, multiples of 1024).
     * The fraction of the result is truncated.
     *
     * @param section the section name, used in the error message
     * @param name the setting name, used in the error message
     * @param raw the text to parse
     * @return the size in bytes
     * @throws RepoFormatException with kind {@code CONFIG} when the text is not a byte quantity or does not fit in 64 bits
     * @implNote A fractional number is accepted only together with a unit ({@code 1.5k} and {@code 1.5b} are accepted,
     *     {@code 1.5} is not), which is what Mercurial 7.2 does.
     */
    public static long parseByteSize(String section, String name, String raw) throws RepoFormatException {
        Matcher m = BYTES.matcher(trimAscii(raw).toLowerCase(Locale.ROOT));
        if (m.matches() && !(m.group(2) == null && m.group(1).contains("."))) {
            long unit = switch (m.group(2) == null ? "b" : m.group(2)) {
                case "k", "kb" -> 1L << 10;
                case "m", "mb" -> 1L << 20;
                case "g", "gb" -> 1L << 30;
                default -> 1L;
            };
            BigDecimal v = new BigDecimal(m.group(1).replaceFirst("^\\+", "")).multiply(BigDecimal.valueOf(unit));
            if (v.abs().compareTo(BigDecimal.valueOf(Long.MAX_VALUE)) <= 0) {
                return v.setScale(0, RoundingMode.DOWN).longValueExact();
            }
        }
        throw error(section, name, "is not a byte quantity", raw);
    }
    /**
     * Splits a text into list words.
     *
     * @param raw the setting text
     * @return the words; may contain empty words
     * @implNote Three steps:
     *     <ol>
     *     <li>Trim: drop trailing spaces and commas, and leading spaces, newlines and commas (a leading tab stays and yields an empty word).</li>
     *     <li>Quote matching: a word that starts with {@code "} extends to the next {@code "} that is not escaped as {@code \"}.</li>
     *     <li>An unmatched {@code "} stays as a character, and the rest is read again with {@code \"} replaced by {@code "}.</li>
     *     </ol>
     *     The results at the edges follow observed Mercurial 7.2 behavior.
     */
    public static List<String> parseList(String raw) {
        int hi = raw.length();
        while (hi > 0 && (raw.charAt(hi - 1) == ' ' || raw.charAt(hi - 1) == ',')) {
            hi--;
        }
        int lo = 0;
        while (lo < hi && isEdgeFiller(raw.charAt(lo))) {
            lo++;
        }
        return new ListCutter(raw.substring(lo, hi)).cutAll();
    }

    /** Scans the trimmed text once from front to back and collects words. The text is replaced only after an unmatched quote. */
    private static final class ListCutter {
        private final List<String> words = new ArrayList<>();
        /** The beginning of a word that is not finished, left by an unmatched quote. */
        private final StringBuilder unfinished = new StringBuilder();
        private String text;
        private int at;
        /** True when the word emitted last was a quoted word with content. */
        private boolean justQuoted;

        ListCutter(String text) {
            this.text = text;
        }

        List<String> cutAll() {
            while (at < text.length()) {
                char c = text.charAt(at);
                if (isDivider(c)) {
                    flushAtDivider();
                } else if (c == '"') {
                    readFromQuote();
                } else {
                    readPlainWord();
                }
            }
            if (unfinished.length() > 0) {
                words.add(unfinished.toString());
            }
            return words;
        }

        private void flushAtDivider() {
            words.add(unfinished.toString());
            unfinished.setLength(0);
            justQuoted = false;
            at = skipDividers(at);
        }

        private int skipDividers(int from) {
            int i = from;
            while (i < text.length() && isDivider(text.charAt(i))) {
                i++;
            }
            return i;
        }

        private void readPlainWord() {
            while (at < text.length() && !isDivider(text.charAt(at))) {
                if (text.startsWith("\\\"", at)) {
                    unfinished.append('"');
                    at += 2;
                } else {
                    unfinished.append(text.charAt(at++));
                }
            }
            words.add(unfinished.toString());
            unfinished.setLength(0);
            justQuoted = false;
            at = skipDividers(at);
        }

        private void readFromQuote() {
            StringBuilder inside = new StringBuilder();
            int i = at + 1;
            while (i < text.length() && text.charAt(i) != '"') {
                if (text.startsWith("\\\"", i)) {
                    inside.append('"');
                    i += 2;
                } else {
                    inside.append(text.charAt(i++));
                }
            }
            if (i == text.length()) {
                strayQuote();
                return;
            }
            words.add(unfinished + inside.toString());
            unfinished.setLength(0);
            at = i + 1;
            if (inside.length() == 0) {
                // empty quotes: swallow all following dividers; at the end of the text one more empty word results
                at = skipDividers(at);
                if (at >= text.length()) {
                    words.add("");
                }
                justQuoted = false;
            } else {
                while (at < text.length() && (text.charAt(at) == ' ' || text.charAt(at) == ',')) {
                    at++;
                }
                justQuoted = true;
            }
        }

        private void strayQuote() {
            String rest = text.substring(at + 1);
            if (rest.isEmpty() && justQuoted && unfinished.length() == 0) {
                // a lone quote at the very end attaches to the preceding quoted word
                int last = words.size() - 1;
                words.set(last, words.get(last) + '"');
                at = text.length();
                return;
            }
            unfinished.append('"');
            text = rest.replace("\\\"", "\"");
            at = 0;
            justQuoted = false;
        }
    }

    /** Characters dropped at the front: space, newline and comma (tabs are not dropped). */
    private static boolean isEdgeFiller(char c) {
        return c == ' ' || c == '\n' || c == ',';
    }

    /** Characters that separate words: ASCII whitespace (space, tab, newline, vertical tab, form feed, CR) and comma. */
    private static boolean isDivider(char c) {
        return isAsciiSpace(c) || c == ',';
    }

    private static boolean isAsciiSpace(char c) {
        return c == ' ' || (c >= '\t' && c <= '\r');
    }

    private static String trimAscii(String s) {
        int b = 0;
        int e = s.length();
        while (b < e && isAsciiSpace(s.charAt(b))) {
            b++;
        }
        while (e > b && isAsciiSpace(s.charAt(e - 1))) {
            e--;
        }
        return s.substring(b, e);
    }

    private static RepoFormatException error(String section, String name, String what, String raw) {
        return new RepoFormatException(HgErrorKind.CONFIG, section + "." + name + " " + what + " ('" + raw + "')");
    }
}
