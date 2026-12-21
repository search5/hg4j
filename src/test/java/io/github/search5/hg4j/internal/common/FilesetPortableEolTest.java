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
package io.github.search5.hg4j.internal.common;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The fileset predicates {@code portable()} and {@code eol()}. Expected values were observed from {@code hg files "set:..."} of hg 7.2 and of the Rust build 7.2.4. */
class FilesetPortableEolTest {
    private static Filesets.Revision revision(Map<String, String> files) {
        return new Filesets.Revision() {
            private String content(byte[] path) {
                return files.get(new String(path, StandardCharsets.ISO_8859_1));
            }

            @Override
            public List<byte[]> paths() {
                return files.keySet().stream().map(p -> p.getBytes(StandardCharsets.ISO_8859_1)).toList();
            }

            @Override
            public String flag(byte[] path) {
                return "";
            }

            @Override
            public long size(byte[] path) {
                return content(path).length();
            }

            @Override
            public InputStream open(byte[] path) {
                return new ByteArrayInputStream(content(path).getBytes(StandardCharsets.ISO_8859_1));
            }

            @Override
            public String contentId(byte[] path) {
                return content(path);
            }

            @Override
            public byte[] copySource(byte[] path) {
                return null;
            }

            @Override
            public Filesets.Revision parent() {
                return revision(Map.of());
            }

            @Override
            public Filesets.Revision resolve(String name) {
                return this;
            }
        };
    }

    private static boolean matches(String expression, Filesets.Revision rev, String path) {
        return Filesets.matcher(expression, rev, null).matches(path.getBytes(StandardCharsets.ISO_8859_1));
    }

    private static void assertPortable(boolean expected, String... paths) {
        for (String p : paths) {
            assertEquals(expected, matches("portable()", revision(Map.of(p, "")), p), p);
        }
    }

    @Test
    void portableNames() {
        assertPortable(true, "a", "a/b", "x.con", ".con", "con .txt", " con", "conx", "com0", "lpt10", "com", "conin$", "clock$",
            "\\a", "a\\b", "a\\\\b", "a/\\b", ".\\a", "..\\a", "~", "a\u007f", "aÿ", "a-b");
    }

    @Test
    void unportableNames() {
        assertPortable(false, "con", "CON", "Prn.txt", "aux.tar.gz", "d/nul", "NUL/f", "com1", "lpt9.x", "a\\con", "a.", "a ",
            "a./b", "a /b", "a.\\b", "a\\", "a\"", "a*", "a:", "a<", "a>", "a?", "a|", "a\u0001", "a\u001f", "a\tb", "a\nb");
    }

    /** S16 M-6a: files whose names, or whose directory names, differ only in case are not portable (see {@code hg help filesets}). */
    @Test
    void namesThatDifferOnlyInCaseAreUnportable() {
        Filesets.Revision r = revision(Map.of("Aa.txt", "", "aA.txt", "", "D/x", "", "d/y", "", "plain", "", "d2/z", ""));
        for (String p : new String[] {"Aa.txt", "aA.txt", "D/x", "d/y"}) {
            assertEquals(false, matches("portable()", r, p), p);
        }
        assertEquals(true, matches("portable()", r, "plain"));
        assertEquals(true, matches("portable()", r, "d2/z"));
    }

    /**
     * Case folding works on whole UTF-8 characters. Two names that differ only in the leading byte (0xC3 versus 0xE3) do not clash,
     * whereas UTF-8 names that really differ only in case do.
     */
    @Test
    void caseFoldingWorksPerUtf8CharacterNotPerByte() {
        String eAcute = new String("\u00e9.txt".getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1); // C3 A9
        String other = "\u00e3\u00a9.txt"; // E3 A9: a byte sequence that is not valid UTF-8 (differs only in the leading byte)
        Filesets.Revision r = revision(Map.of(eAcute, "", other, ""));
        assertEquals(true, matches("portable()", r, eAcute));
        assertEquals(true, matches("portable()", r, other));
        String upper = new String("\u00c9.txt".getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
        Filesets.Revision clash = revision(Map.of(eAcute, "", upper, ""));
        assertEquals(false, matches("portable()", clash, eAcute));
        assertEquals(false, matches("portable()", clash, upper));
    }

    @Test
    void backslashBeforeSlashIsUnportable() {
        assertPortable(false, "d\\/f", "\\/b", "a\\\\/b");
    }

    @Test
    void eolStyles() {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("dos", "a\r\n");
        files.put("unix", "a\n");
        files.put("mac", "a\r");
        Filesets.Revision rev = revision(files);
        Map<String, String> styles = Map.of("dos", "dos", "win", "dos", "'win'", "dos", "unix", "unix", "mac", "mac");
        styles.forEach((style, only) -> files.keySet()
            .forEach(f -> assertEquals(f.equals(only), matches("eol(" + style + ")", rev, f), style + " " + f)));
        for (String unknown : List.of("windows", "crlf", "lf", "cr", "Win", "DOS", "native", "''")) {
            files.keySet().forEach(f -> assertEquals(false, matches("eol(" + unknown + ")", rev, f), unknown + " " + f));
        }
    }
}
