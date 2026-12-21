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
package io.github.search5.hg4j.internal.commit;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.common.FileMatcher;
import io.github.search5.hg4j.internal.common.FilePatterns;
import io.github.search5.hg4j.internal.config.ConfigValues;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Built-in line ending conversion: converts commit input to its stored form using the {@code .hgeol} rules of the tree being
 * committed.
 *
 * <p>The first matching entry of {@code [patterns]} decides; a pattern without a prefix is a glob anchored at the root.
 * The values {@code LF}, {@code CRLF} and {@code native} (from {@code [repository] native}, default LF) select the stored
 * form; {@code BIN} and unknown values leave the content alone, as does content that contains a NUL byte. A run of
 * {@code \r*\n} counts as one line ending. Content that mixes CRLF and bare LF is rejected while
 * {@code eol.only-consistent} is true (the default). If {@code eol.fix-trailing-newline} is true (default false), a line
 * ending is appended to content that lacks one. Values in the {@code [eol]} section of {@code .hgeol} override the
 * repository configuration.
 *
 * @implNote The rules follow the eol extension of Mercurial 7.2 as observed. Instances are immutable and thread safe.
 */
final class EolRules {
    private enum Style { LF, CRLF, BIN }

    private record Rule(FileMatcher matcher, Style style) {}

    private static final Pattern SECTION = Pattern.compile("\\[([^\\[]+)\\]");
    private static final Pattern ITEM = Pattern.compile("([^=\\s][^=]*?)\\s*=\\s*(.*)");

    private final List<Rule> rules;
    private final boolean onlyConsistent;
    private final boolean fixTrailingNewline;

    private EolRules(List<Rule> rules, boolean onlyConsistent, boolean fixTrailingNewline) {
        this.rules = rules;
        this.onlyConsistent = onlyConsistent;
        this.fixTrailingNewline = fixTrailingNewline;
    }

    /**
     * Parses a {@code .hgeol} file.
     *
     * @param hgeol the file text, or {@code null} for no rules
     * @param repoOnlyConsistent the repository setting {@code eol.only-consistent}, or {@code null} if unset
     * @param repoFixTrailing the repository setting {@code eol.fix-trailing-newline}, or {@code null} if unset
     * @return the rules
     * @throws RepoFormatException if a boolean value is malformed
     * @implNote Lines outside any section and lines that do not look like {@code key = value} are skipped silently. A
     *     pattern that appears again replaces the earlier value but keeps its position.
     */
    static EolRules parse(byte @Nullable [] hgeol, @Nullable String repoOnlyConsistent, @Nullable String repoFixTrailing)
            throws RepoFormatException {
        boolean only = repoOnlyConsistent == null || ConfigValues.parseBool("eol", "only-consistent", repoOnlyConsistent);
        boolean fix = repoFixTrailing != null && ConfigValues.parseBool("eol", "fix-trailing-newline", repoFixTrailing);
        java.util.LinkedHashMap<String, String> patterns = new java.util.LinkedHashMap<>(); // a repeated pattern only changes the value, as in configuration files
        String nativeStyle = "LF";
        if (hgeol != null) {
            String section = null;
            for (String raw : new String(hgeol, StandardCharsets.ISO_8859_1).split("\n", -1)) {
                String line = raw.endsWith("\r") ? raw.substring(0, raw.length() - 1) : raw;
                if (line.isBlank() || line.charAt(0) == '#' || line.charAt(0) == ';') {
                    continue;
                }
                Matcher sm = SECTION.matcher(line);
                if (line.charAt(0) == '[' && sm.lookingAt()) {
                    section = sm.group(1);
                    continue;
                }
                Matcher m = ITEM.matcher(line);
                if (section == null || !m.matches()) {
                    continue;
                }
                String key = m.group(1);
                String value = m.group(2).strip();
                switch (section) {
                    case "patterns" -> patterns.put(key, value);
                    case "repository" -> {
                        if (key.equals("native")) {
                            nativeStyle = value;
                        }
                    }
                    case "eol" -> {
                        if (key.equals("only-consistent")) {
                            only = ConfigValues.parseBool("eol", key, value);
                        } else if (key.equals("fix-trailing-newline")) {
                            fix = ConfigValues.parseBool("eol", key, value);
                        }
                    }
                    default -> {
                    }
                }
            }
        }
        List<Rule> rules = new ArrayList<>();
        for (var p : patterns.entrySet()) {
            String up = p.getValue().toUpperCase(java.util.Locale.ROOT);
            if (up.equals("NATIVE")) {
                up = nativeStyle.toUpperCase(java.util.Locale.ROOT).equals("CRLF") ? "CRLF" : "LF";
            }
            Style style = switch (up) {
                case "LF" -> Style.LF;
                case "CRLF" -> Style.CRLF;
                case "BIN" -> Style.BIN;
                default -> null;
            };
            if (style != null) {
                rules.add(new Rule(FilePatterns.configPattern(p.getKey()), style));
            }
        }
        return new EolRules(List.copyOf(rules), only, fix);
    }

    /** Returns whether there is no rule with an effect. */
    boolean isEmpty() {
        return rules.isEmpty();
    }

    private @Nullable Style styleOf(byte[] path) {
        for (Rule r : rules) {
            if (r.matcher().matches(path)) {
                return r.style() == Style.BIN ? null : r.style();
            }
        }
        return null;
    }

    /**
     * Converts the content if a rule matches the path.
     *
     * @param path the file path in bytes
     * @param open opens the same content from the start; it is called twice (scan, then conversion)
     * @param out receives the converted content; nothing is written when the result is {@code false}
     * @return {@code true} if converted content was written, {@code false} if the content must be used unchanged
     * @throws CommitException with kind {@code FILTER} if the line endings are mixed while {@code only-consistent} is true
     * @throws Exception if {@code open} or the I/O fails
     * @implNote The scan stops at the first NUL byte, which marks binary content. The conversion streams through a 64 KiB
     *     buffer; carriage returns are held back until the next byte shows whether they belong to a line ending, so a lone
     *     {@code \r} is kept and a run of {@code \r} before {@code \n} is replaced together with it. Heap use does not depend
     *     on the content size.
     */
    boolean apply(byte[] path, java.util.concurrent.Callable<InputStream> open, OutputStream out) throws Exception {
        Style style = styleOf(path);
        if (style == null) {
            return false;
        }
        boolean nul = false;
        boolean crlf = false;
        boolean bareLf = false;
        long total = 0;
        int last = -1;
        try (InputStream in = open.call()) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) >= 0 && !nul) {
                for (int i = 0; i < n; i++) {
                    byte b = buf[i];
                    if (b == 0) {
                        nul = true;
                        break;
                    }
                    if (b == '\n') {
                        if (last == '\r') {
                            crlf = true;
                        } else {
                            bareLf = true;
                        }
                    }
                    last = b & 0xff;
                }
                total += n;
            }
        }
        if (nul) {
            return false;
        }
        if (onlyConsistent && crlf && bareLf) {
            throw new CommitException(HgErrorKind.FILTER, "inconsistent newline style in " + io.github.search5.hg4j.internal.common.TextDecoding.decode(path, java.nio.charset.StandardCharsets.ISO_8859_1));
        }
        boolean addNewline = fixTrailingNewline && total > 0 && last != '\n';
        byte[] eol = style == Style.CRLF ? new byte[] {'\r', '\n'} : new byte[] {'\n'};
        try (InputStream in = open.call()) {
            byte[] buf = new byte[1 << 16];
            byte[] obuf = new byte[(1 << 16) + 8];
            int o = 0;
            int n;
            long pendingCr = 0;
            while ((n = in.read(buf)) >= 0) {
                for (int i = 0; i < n; i++) {
                    byte b = buf[i];
                    if (b == '\r') {
                        pendingCr++;
                        continue;
                    }
                    if (o + pendingCr + 2 > obuf.length) {
                        out.write(obuf, 0, o);
                        o = 0;
                    }
                    if (b == '\n') {
                        pendingCr = 0;
                        for (byte e : eol) {
                            obuf[o++] = e;
                        }
                    } else {
                        for (; pendingCr > 0; pendingCr--) {
                            if (o == obuf.length) {
                                out.write(obuf, 0, o);
                                o = 0;
                            }
                            obuf[o++] = '\r';
                        }
                        obuf[o++] = b;
                    }
                }
            }
            out.write(obuf, 0, o);
            if (addNewline) {
                out.write(eol);
            } else {
                for (; pendingCr > 0; pendingCr--) {
                    out.write('\r');
                }
            }
        }
        return true;
    }

}
