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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import vectors.Json;

/**
 * V06: observation-based corrections to S16. Where there is no reference answer, the expected values are what real hg 7.2 and Rust hg 7.2.4 do (run 2026-12-03; both builds agree):
 * P-1a (code points next to the ignorable characters), the name rules of portable(), relre and re, T-3 date strings, R-4 random input and the regex limits.
 */
class S16ObservationTest {
    /** A revision that holds only paths. */
    private static final class PathsRevision implements Filesets.Revision {
        private final List<byte[]> paths = new ArrayList<>();

        PathsRevision(List<String> latin1Names) {
            for (String n : latin1Names) {
                paths.add(n.getBytes(StandardCharsets.ISO_8859_1));
            }
        }

        @Override
        public List<byte[]> paths() {
            return paths;
        }

        @Override
        public String flag(byte[] path) {
            return "";
        }

        @Override
        public long size(byte[] path) {
            return 1;
        }

        @Override
        public InputStream open(byte[] path) {
            return new ByteArrayInputStream("x".getBytes(StandardCharsets.US_ASCII));
        }

        @Override
        public String contentId(byte[] path) {
            return "x";
        }

        @Override
        public byte[] copySource(byte[] path) {
            return null;
        }

        @Override
        public Filesets.Revision parent() {
            return FixtureRevision.EMPTY;
        }

        @Override
        public Filesets.Revision resolve(String name) {
            throw new HgInputException(HgInputException.Kind.INVALID_PATTERN, "unknown revision");
        }
    }

    private static String u8(String s) {
        return new String(s.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
    }

    private static TreeSet<String> select(String expr, Filesets.Revision rev) {
        TreeSet<String> out = new TreeSet<>();
        FileMatcher m = Filesets.matcher(expr, rev, null);
        for (byte[] p : rev.paths()) {
            if (m.matches(p)) {
                out.add(new String(p, StandardCharsets.ISO_8859_1));
            }
        }
        return out;
    }

    // ---- P-1a ----

    @Test
    void P1a_무시_대상이_아닌_이웃_코드_포인트는_점hg_조각이_되지_않는다() {
        // code points that real hg accepts and that are not default ignorable characters (P-1c) either
        for (int cp : new int[] {0x2070, 0x202F, 0xFEFE, 0x2010, 0x00AC, 0x00AE, 0x2028, 0x2009, 0x1D17B, 0x1BCA4, 0xE1000, 0xFFF9}) {
            String z = new String(Character.toChars(cp));
            String p = ".h" + z + "g/x";
            assertThat(RepoPathRules.isValidPath(p.getBytes(StandardCharsets.UTF_8))).as("U+%04X 는 무시 문자가 아님", cp).isTrue();
        }
    }

    @Test
    void P1a_무시_문자가_앞_가운데_뒤_점과_공백_섞임에_있어도_거절하고_hg_틸드_꼴은_이_서버가_hg_보다_엄격하다() {
        String z = "‪";
        String zw = "‌";
        for (String bad : new String[] {z + ".hg/x", ".hg" + z + "/x", ".hg" + z + "./x", ".hg." + z + "/x",
            "." + z + "hg" + z + ". ./x", ".hg " + z + "/x", ".hg " + z + "."}) {
            assertThat(RepoPathRules.isValidPath(bad.getBytes(StandardCharsets.UTF_8))).as(bad).isFalse();
        }
        // real hg accepts the following (it does not judge the hg~digits form without stripping ignorable characters); this server rejects them per P-1, deliberately stricter
        for (String strict : new String[] {z + "hg~1/x", "hg" + z + "~1./x", "HG8B6C~2" + zw + "/x"}) {
            assertThat(RepoPathRules.isValidPath(strict.getBytes(StandardCharsets.UTF_8))).as(strict).isFalse();
        }
    }

    // ---- portable() ----

    @Test
    void portable_은_백슬래시를_조각_구분으로_보고_관찰한_이름_표와_같다() {
        // observation (the standard build and the Rust build agree): name -> whether it is portable
        Object[][] table = {
            {"ok.txt", true}, {"aux", false}, {"AUX", false}, {"aux.txt", false}, {"Aux.c.d", false}, {"con", false}, {"con.txt", false},
            {"prn", false}, {"nul", false}, {"NUL", false}, {"com1", false}, {"com9", false}, {"COM5.x", false}, {"com0", true},
            {"com10", true}, {"lpt1", false}, {"lpt9.x", false}, {"lpt0", true}, {"clock$", true}, {"clock$.x", true},
            {"dir/aux/x", false}, {"dir/aux", false}, {"a:b", false}, {"a*b", false}, {"a?b", false}, {"a\"b", false},
            {"a<b", false}, {"a>b", false}, {"a|b", false}, {"trail.", false}, {"trail ", false}, {"a/trail./b", false},
            {"a/trail /b", false}, {"ctl\u0001x", false}, {"ctl\u001fx", false}, {"del\u007fx", true}, {"tab\tx", false},
            {"auxÂ ", true}, {"a b", true}, {"AuX.TXT", false}, {"conin$", true}, {"conout$", true}, {"con.", false},
            {".aux", true}, {"x.aux", true}, {"aux .txt", true}, {"com1 .x", true}, {"prn .c", true}, {"nul .x", true}, {"lpt1.", false},
            {"ÿþ", true}, {"x\u0080y", true}, {"Â\u0085", true}, {"a\u007f.", false}, {"comÂ¹", true},
            // backslash acts as a separator and each component follows the same rules; a trailing backslash is not allowed, an empty component at the start or in the middle is fine
            {"a\\b", true}, {"a\\b\\c", true}, {"AUX\\", false}, {"\\", false}, {"aux\\x", false}, {"x\\aux", false}, {"a\\\\b", true},
            {"x\\con.txt", false}, {"x\\trail.\\y", false}, {"x\\trail.", false}, {"x\\ ", false}, {"a\\.\\b", true}, {"a\\..\\b", true},
            {"\\x", true}, {"x\\", false}, {"a\\b ", false}, {"x\\ aux", true}, {"a\\b\\", false}, {"\\\\", false}, {"a/\\b", true},
            {"x con", true}, {"a/aux .x/b", true}, {"x\\\\", false}, {"a/ b", true}, {"a\\ b", true},
        };
        List<String> names = new ArrayList<>();
        for (Object[] r : table) {
            names.add((String) r[0]);
        }
        PathsRevision rev = new PathsRevision(names);
        TreeSet<String> portable = select("portable()", rev);
        List<String> wrong = new ArrayList<>();
        for (Object[] r : table) {
            if (portable.contains((String) r[0]) != (Boolean) r[1]) {
                wrong.add(r[0] + " 기대 " + r[1]);
            }
        }
        assertThat(wrong).isEmpty();
    }

    // ---- relre and re ----

    @Test
    void relre_와_re_는_두_판_hg_의_관찰과_같다() {
        PathsRevision rev = new PathsRevision(List.of("a.c", "dir/b.c", "dir/sub/c.c", "x/dirx/e.c", u8("café.txt"), "dir/a.c.bak", "AB.c",
            "ab/c_d"));
        Object[][] table = {
            {"relre:b", List.of("ab/c_d", "dir/a.c.bak", "dir/b.c", "dir/sub/c.c")}, {"relre:^b", List.of()},
            {"relre:^dir", List.of("dir/a.c.bak", "dir/b.c", "dir/sub/c.c")},
            {"relre:c$", List.of("AB.c", "a.c", "dir/b.c", "dir/sub/c.c", "x/dirx/e.c")},
            {"relre:/c", List.of("ab/c_d", "dir/sub/c.c")}, {"relre:\\.c$", List.of("AB.c", "a.c", "dir/b.c", "dir/sub/c.c", "x/dirx/e.c")},
            {"relre:(a|b)\\.c", List.of("a.c", "dir/a.c.bak", "dir/b.c")}, {"relre:^$", List.of()},
            {"re:dir", List.of("dir/a.c.bak", "dir/b.c", "dir/sub/c.c")}, {"re:^dir/b", List.of("dir/b.c")}, {"re:b", List.of()},
            {"relre:(?i)ab", List.of("AB.c", "ab/c_d")}, {"relre:caf.\\.txt", List.of()}, {"relre:caf\\xc3\\xa9", List.of(u8("café.txt"))},
            {"relre:" + "é", List.of(u8("café.txt"))}, {"relre:[a-c]\\.c$", List.of("a.c", "dir/b.c", "dir/sub/c.c")},
            {"relre:a b", List.of()}, {"relre:\\s", List.of()}, {"relre:\\w+\\.bak", List.of("dir/a.c.bak")},
            {"relre:^(dir|x)/", List.of("dir/a.c.bak", "dir/b.c", "dir/sub/c.c", "x/dirx/e.c")},
        };
        List<String> wrong = new ArrayList<>();
        for (Object[] r : table) {
            @SuppressWarnings("unchecked")
            List<String> want = (List<String>) r[1];
            String expr = "'" + r[0] + "'";
            // the observations were written in the Python r'...' form: escapes are not unescaped
            TreeSet<String> got = select("r" + expr, rev);
            if (!got.equals(new TreeSet<>(want))) {
                wrong.add(r[0] + " 기대 " + want + " 실제 " + got);
            }
        }
        assertThat(wrong).isEmpty();
        assertThat(select("r'relre:'", rev)).hasSize(8);
    }

    // ---- regex limits ----

    @Test
    void 아주_깊게_겹친_묶음과_선택은_스택을_쓰지_않고_모양_오류나_자원_오류로_끝난다() {
        int depth = 30_000; // within the pattern length limit (65536)
        String nested = "(".repeat(depth) + "a" + ")".repeat(depth);
        assertThatThrownBy(() -> PyRegex.compile(nested)).isInstanceOf(HgInputException.class);
        String lookNested = "(?:".repeat(depth / 2) + "a" + ")".repeat(depth / 2);
        assertThatThrownBy(() -> PyRegex.compile(lookNested)).isInstanceOf(HgInputException.class);
        String alts = "a|".repeat(30_000) + "b";
        assertThat(PyRegex.compile(alts)).isNotNull(); // a flat alternation is accepted
        String classes = "[" + "a".repeat(60_000) + "]";
        assertThat(PyRegex.compile(classes)).isNotNull();
    }

    @Test
    void 지수적_되돌림과_긴_입력의_스택_소모는_자원_한도_오류로_끝나고_시간이_한정된다() {
        long t0 = System.nanoTime();
        String evilName = "a".repeat(70) + "!";
        PathsRevision rev = new PathsRevision(List.of(evilName));
        assertThatThrownBy(() -> select("r'relre:(a|aa)+\\1b'", rev)).isInstanceOfSatisfying(HgInputException.class,
            e -> assertThat(e.kind()).isEqualTo(HgInputException.Kind.RESOURCE));
        String longText = "ab".repeat(400_000);
        assertThatThrownBy(() -> PyRegex.matches(PyRegex.compile("(?:a|b)*c"), longText, false, PyRegex.DEFAULT_STEP_LIMIT))
            .isInstanceOfSatisfying(HgInputException.class, e -> assertThat(e.kind()).isEqualTo(HgInputException.Kind.RESOURCE));
        assertThat((System.nanoTime() - t0) / 1_000_000_000L).as("초").isLessThan(60);
    }

    @Test
    void 조건_묶음은_지원하지_않고_깨끗이_모양_오류로_거절한다() {
        for (String p : new String[] {"(a)?(?(1)b|c)", "(?(1)a|b)", "(?P<n>a)(?(n)b)"}) {
            assertThatThrownBy(() -> PyRegex.compile(p)).as(p).isInstanceOfSatisfying(HgInputException.class,
                e -> assertThat(e.kind()).isEqualTo(HgInputException.Kind.INVALID_PATTERN));
        }
    }

    // ---- window boundary (M-6e D-S9b: window 32 MiB, overlap 1 MiB) ----

    /** One large file filled with zeros with a text planted at one position (streamed, never loaded into the heap). */
    private static final class SparseRevision implements Filesets.Revision {
        private final long size;
        private final long at;
        private final byte[] needle;

        SparseRevision(long size, long at, byte[] needle) {
            this.size = size;
            this.at = at;
            this.needle = needle;
        }

        @Override
        public List<byte[]> paths() {
            return List.of("big".getBytes(StandardCharsets.ISO_8859_1));
        }

        @Override
        public String flag(byte[] path) {
            return "";
        }

        @Override
        public long size(byte[] path) {
            return size;
        }

        @Override
        public InputStream open(byte[] path) {
            return new InputStream() {
                private long pos;

                @Override
                public int read() {
                    byte[] one = new byte[1];
                    int n = read(one, 0, 1);
                    return n < 0 ? -1 : one[0] & 0xff;
                }

                @Override
                public int read(byte[] b, int off, int len) {
                    if (pos >= size) {
                        return -1;
                    }
                    int n = (int) Math.min(len, size - pos);
                    for (int i = 0; i < n; i++) {
                        long p = pos + i;
                        b[off + i] = p >= at && p < at + needle.length ? needle[(int) (p - at)] : 0;
                    }
                    pos += n;
                    return n;
                }
            };
        }

        @Override
        public String contentId(byte[] path) {
            return "big";
        }

        @Override
        public byte[] copySource(byte[] path) {
            return null;
        }

        @Override
        public Filesets.Revision parent() {
            return FixtureRevision.EMPTY;
        }

        @Override
        public Filesets.Revision resolve(String name) {
            throw new HgInputException(HgInputException.Kind.INVALID_PATTERN, "unknown revision");
        }
    }

    @Test
    void 창_경계에_걸친_일치도_찾고_파일_끝_표지는_창_끝이_아니라_파일_끝이다() {
        long window = 32L << 20;
        byte[] needle = "needle".getBytes(StandardCharsets.ISO_8859_1);
        SparseRevision straddle = new SparseRevision(window + (8L << 20), window - 3, needle);
        assertThat(select("grep('needle')", straddle)).hasSize(1);
        assertThat(select("grep('ne\\x00+edle')", straddle)).isEmpty(); // the planted text has no 0 between ne and edle
        assertThat(select("grep('needle$')", straddle)).isEmpty(); // the end of a window is not the end of the file
        assertThat(select("grep('^needle')", straddle)).isEmpty(); // the start of a window is not the start of the file
        assertThat(select("grep('\\Aneedle')", straddle)).isEmpty();
        assertThat(select("grep('needle\\Z')", straddle)).isEmpty();
        // a match at the very end of the file is found regardless of the window layout
        SparseRevision tail = new SparseRevision(window + (8L << 20), window + (8L << 20) - needle.length, needle);
        assertThat(select("grep('needle$')", tail)).hasSize(1);
        assertThat(select("grep('needle\\Z')", tail)).hasSize(1);
        SparseRevision head = new SparseRevision(window + (8L << 20), 0, needle);
        assertThat(select("grep('^needle')", head)).hasSize(1);
        assertThat(select("grep('\\Aneedle')", head)).hasSize(1);
    }

    @Test
    void 창보다_긴_일치는_한도_안에서만_보장되고_터지지_않는다() {
        // x then z in a 40 MiB zero-filled text, with xyz placed at (32 MiB - 100): a single match longer than the overlap (1 MiB) may be missed (a documented limit); here we only check that it finishes without an error
        long size = 40L << 20;
        SparseRevision rev = new SparseRevision(size, (32L << 20) - 100, "xyz".getBytes(StandardCharsets.ISO_8859_1));
        select("grep('(?s)x.*z')", rev);
        select("grep('(?s)a.*z')", rev);
    }

    // ---- R-4 random input (fixed seed) ----

    @Test
    void 무작위_정규식과_모양과_fileset_식은_모양_오류나_자원_오류_말고는_예외가_없고_시간이_한정된다() {
        String[] atoms = {"a", "b", ".", "*", "+", "?", "(", ")", "[", "]", "|", "^", "$", "\\", "\\d", "\\w", "(?:", "(?P<n>", "(?P=n)",
            "(?=", "(?!", "(?<=", "{2}", "{1,", "}", "-", "é", "\\1", "(?i)", "(?#", "x", "\n", "\\x4", "\\Z", "[^", "*?", "++"};
        String[] prefixes = {"", "re:", "relre:", "glob:", "path:", "rootglob:", "relglob:", "filepath:", "rootfilesin:", "set:", "bogus:"};
        PathsRevision rev = new PathsRevision(List.of("a.c", "dir/b.c", "ab/c_d", "é"));
        Random rnd = new Random(20261203L);
        long t0 = System.nanoTime();
        for (int i = 0; i < 4000; i++) {
            StringBuilder sb = new StringBuilder(prefixes[rnd.nextInt(prefixes.length)]);
            int n = 1 + rnd.nextInt(12);
            for (int k = 0; k < n; k++) {
                sb.append(atoms[rnd.nextInt(atoms.length)]);
            }
            String pat = u8(sb.toString());
            for (java.util.function.Consumer<String> run : List.<java.util.function.Consumer<String>>of(
                p -> PyRegex.compile(p), p -> select("r'" + p.replace("'", "") + "'", rev), p -> select(p.replace("'", ""), rev),
                p -> FilePatterns.pathArguments(null, List.of(p), null).matches("dir/b.c".getBytes(StandardCharsets.ISO_8859_1)),
                p -> FilePatterns.includeExclude(null, List.of(p), List.of(), null).matches("a.c".getBytes(StandardCharsets.ISO_8859_1)))) {
                try {
                    run.accept(pat);
                } catch (HgInputException expected) {
                    // only a pattern error or a resource error is allowed
                } catch (RuntimeException | StackOverflowError e) {
                    throw new AssertionError("뜻밖의 예외: " + pat.replace("\n", "\\n") + " -> " + e, e);
                }
            }
        }
        assertThat((System.nanoTime() - t0) / 1_000_000_000L).as("초").isLessThan(90);
    }

    @Test
    void 무작위_경로_바이트는_P1_판정이_예외_없이_끝난다() {
        Random rnd = new Random(11L);
        for (int i = 0; i < 20_000; i++) {
            byte[] b = new byte[rnd.nextInt(24)];
            rnd.nextBytes(b);
            if (rnd.nextBoolean() && b.length > 0) {
                b[rnd.nextInt(b.length)] = '/';
            }
            RepoPathRules.isValidPath(b);
        }
        byte[] huge = new byte[8_000_000];
        java.util.Arrays.fill(huge, (byte) 'a');
        assertThat(RepoPathRules.isValidPath(huge)).isTrue();
    }

    // ---- T-3 date strings ----

    /** Reference clock of the observations: 2026-12-03 UTC. Texts that omit the year or the date use this clock. */
    private static final Instant NOW = Instant.ofEpochSecond(1796290495L);

    private static final String[][] OBSERVED = {
            {"2006-12-06 13:18:29", "1165411109 0", "1165429109 18000"},
            {"2006-12-06 13:18", "1165411080 0", "1165429080 18000"},
            // hg reads "13" as 1:03 (a strptime accident); we do not follow it and reject (T-3, 2026-12-08)
            {"2006-12-06 13", "ERR:invalid date: '2006-12-06 13'", "ERR:invalid date: '2006-12-06 13'"},
            {"2006-12-06", "1165363200 0", "1165381200 18000"},
            {"2006-12", "ERR:invalid date: '2006-12'", "ERR:invalid date: '2006-12'"},
            {"2006", "ERR:invalid date: '2006'", "ERR:invalid date: '2006'"},
            {"2006-12-6", "1165363200 0", "1165381200 18000"},
            {"2006-1-06", "1136505600 0", "1136523600 18000"},
            {"06-12-06", "ERR:invalid date: '06-12-06'", "ERR:invalid date: '06-12-06'"},
            {"12/6/2006", "1165363200 0", "1165381200 18000"},
            {"12/6/06", "1165363200 0", "1165381200 18000"},
            {"12/6", "1796515200 0", "1796533200 18000"},
            {"6/12", "1781222400 0", "1781236800 14400"},
            {"Dec 6 2006", "1165363200 0", "1165381200 18000"},
            {"December 6 2006", "ERR:invalid date: 'December 6 2006'", "ERR:invalid date: 'December 6 2006'"},
            {"Dec 6, 2006", "ERR:invalid date: 'Dec 6, 2006'", "ERR:invalid date: 'Dec 6, 2006'"},
            {"Dec 6", "1796515200 0", "1796533200 18000"},
            {"Dec", "ERR:invalid date: 'Dec'", "ERR:invalid date: 'Dec'"},
            {"Dec 2006", "ERR:invalid date: 'Dec 2006'", "ERR:invalid date: 'Dec 2006'"},
            {"6 Dec 2006", "ERR:invalid date: '6 Dec 2006'", "ERR:invalid date: '6 Dec 2006'"},
            {"Dec 06 13:18:29 2006", "1165411109 0", "1165429109 18000"},
            {"Wed Dec 6 13:18:29 2006", "1165411109 0", "1165429109 18000"},
            {"Wed Dec  6 13:18:29 2006", "1165411109 0", "1165429109 18000"},
            {"Wed, 06 Dec 2006 13:18:29", "1165411109 0", "1165429109 18000"},
            {"Wed, 06 Dec 2006 13:18:29 +0900", "1165378709 -32400", "1165378709 -32400"},
            {"Wed, 06 Dec 2006 13:18:29 -0000", "1165411109 0", "1165411109 0"},
            {"13:18:29", "1796303909 0", "1796321909 18000"},
            {"13:18", "1796303880 0", "1796321880 18000"},
            {"1:18 PM", "ERR:invalid date: '1:18 PM'", "ERR:invalid date: '1:18 PM'"},
            {"1:18:29 PM", "ERR:invalid date: '1:18:29 PM'", "ERR:invalid date: '1:18:29 PM'"},
            {"2006-12-06 1:18 PM", "ERR:invalid date: '2006-12-06 1:18 PM'", "ERR:invalid date: '2006-12-06 1:18 PM'"},
            {"2006-12-06 13:18:29 EST", "ERR:invalid date: '2006-12-06 13:18:29 EST'", "ERR:invalid date: '2006-12-06 13:18:29 EST'"},
            {"2006-12-06 13:18:29 PST", "ERR:invalid date: '2006-12-06 13:18:29 PST'", "ERR:invalid date: '2006-12-06 13:18:29 PST'"},
            {"2006-12-06 13:18:29 CET", "ERR:invalid date: '2006-12-06 13:18:29 CET'", "ERR:invalid date: '2006-12-06 13:18:29 CET'"},
            {"2006-12-06 13:18:29 Z", "ERR:invalid date: '2006-12-06 13:18:29 Z'", "ERR:invalid date: '2006-12-06 13:18:29 Z'"},
            {"2006-12-06 13:18:29 +09", "ERR:invalid date: '2006-12-06 13:18:29 +09'", "ERR:invalid date: '2006-12-06 13:18:29 +09'"},
            {"2006-12-06 13:18:29 +0900", "1165378709 -32400", "1165378709 -32400"},
            {"2006-12-06 13:18:29 +09:00", "ERR:invalid date: '2006-12-06 13:18:29 +09:00'", "ERR:invalid date: '2006-12-06 13:18:29 +09:00'"},
            {"2006-12-06 13:18:29 -0530", "1165430909 19800", "1165430909 19800"},
            {"2006-12-06T13:18:29", "1165411109 0", "1165429109 18000"},
            {"2006-12-06T13:18:29Z", "1165411109 0", "1165411109 0"},
            {"2006-12-06T13:18:29+0900", "1165378709 -32400", "1165378709 -32400"},
            {"2006-12-06T13:18:29.123", "ERR:invalid date: '2006-12-06T13:18:29.123'", "ERR:invalid date: '2006-12-06T13:18:29.123'"},
            {"2006-12-06 13:18:29.5", "ERR:invalid date: '2006-12-06 13:18:29.5'", "ERR:invalid date: '2006-12-06 13:18:29.5'"},
            {"20061206", "ERR:invalid date: '20061206'", "ERR:invalid date: '20061206'"},
            {"20061206131829", "ERR:invalid date: '20061206131829'", "ERR:invalid date: '20061206131829'"},
            {"200612061318", "ERR:invalid date: '200612061318'", "ERR:invalid date: '200612061318'"},
            {"0", "ERR:invalid date: '0'", "ERR:invalid date: '0'"},
            {"1700000000", "ERR:invalid date: '1700000000'", "ERR:invalid date: '1700000000'"},
            {"1700000000.5", "ERR:invalid date: '1700000000.5'", "ERR:invalid date: '1700000000.5'"},
            {"-1", "ERR:invalid date: '-1'", "ERR:invalid date: '-1'"},
            {"-5 0", "-5 0", "-5 0"},
            {"1700000000 0", "1700000000 0", "1700000000 0"},
            {"1700000000 -32400", "1700000000 -32400", "1700000000 -32400"},
            {"1700000000 +32400", "1700000000 32400", "1700000000 32400"},
            {"1700000000 UTC", "ERR:invalid date: '1700000000 UTC'", "ERR:invalid date: '1700000000 UTC'"},
            {"1700000000.5 0", "ERR:invalid date: '1700000000.5 0'", "ERR:invalid date: '1700000000.5 0'"},
            {"tomorrow", "ERR:invalid date: 'tomorrow'", "ERR:invalid date: 'tomorrow'"},
            {"Dec 6 2006 +0900", "1165330800 -32400", "1165330800 -32400"},
            {"2006-12-06 +0900", "1165330800 -32400", "1165330800 -32400"},
            {"2006-02-29", "ERR:invalid date: '2006-02-29'", "ERR:invalid date: '2006-02-29'"},
            {"2008-02-29", "1204243200 0", "1204261200 18000"},
            {"2006-04-31", "ERR:invalid date: '2006-04-31'", "ERR:invalid date: '2006-04-31'"},
            {"2006-13-01", "ERR:invalid date: '2006-13-01'", "ERR:invalid date: '2006-13-01'"},
            {"2006-00-10", "ERR:invalid date: '2006-00-10'", "ERR:invalid date: '2006-00-10'"},
            {"2006-12-00", "ERR:invalid date: '2006-12-00'", "ERR:invalid date: '2006-12-00'"},
            {"2006-12-32", "ERR:invalid date: '2006-12-32'", "ERR:invalid date: '2006-12-32'"},
            {"24:00", "ERR:invalid date: '24:00'", "ERR:invalid date: '24:00'"},
            {"2006-12-06 24:00", "ERR:invalid date: '2006-12-06 24:00'", "ERR:invalid date: '2006-12-06 24:00'"},
            {"2006-12-06 25:00", "ERR:invalid date: '2006-12-06 25:00'", "ERR:invalid date: '2006-12-06 25:00'"},
            {"2006-12-06 13:60", "ERR:invalid date: '2006-12-06 13:60'", "ERR:invalid date: '2006-12-06 13:60'"},
            {"2006-12-06 13:18:60", "1165411140 0", "1165429140 18000"},
            {"2006-12-06 13:18:61", "1165411141 0", "1165429141 18000"},
            {"2006-12-06 13:18:29 +2400", "ERR:impossible time zone offset: -86400", "ERR:impossible time zone offset: -86400"},
            {"2006-12-06 13:18:29 +1500", "ERR:impossible time zone offset: -54000", "ERR:impossible time zone offset: -54000"},
            {"2006-12-06 13:18:29 -1400", "ERR:impossible time zone offset: 50400", "ERR:impossible time zone offset: 50400"},
            {"2006-12-06 13:18:29 -1500", "ERR:impossible time zone offset: 54000", "ERR:impossible time zone offset: 54000"},
            {"2006-12-06 13:18:29 +1200", "1165367909 -43200", "1165367909 -43200"},
            {"0000-01-01", "ERR:invalid date: '0000-01-01'", "ERR:invalid date: '0000-01-01'"},
            {"1900-01-01", "ERR:date exceeds 32 bits: -2208988800", "ERR:date exceeds 32 bits: -2208970800"},
            {"1970-01-01", "0 0", "18000 18000"},
            {"1901-12-13 20:45:52 +0000", "-2147483648 0", "-2147483648 0"},
            {"1901-12-13 20:45:51 +0000", "ERR:date exceeds 32 bits: -2147483649", "ERR:date exceeds 32 bits: -2147483649"},
            {"2038-01-19 03:14:07 +0000", "2147483647 0", "2147483647 0"},
            {"2038-01-19 03:14:08 +0000", "ERR:date exceeds 32 bits: 2147483648", "ERR:date exceeds 32 bits: 2147483648"},
            {"9999-12-31", "ERR:date exceeds 32 bits: 253402214400", "ERR:date exceeds 32 bits: 253402232400"},
            {"2006-12-06 00:00:00 +0900", "1165330800 -32400", "1165330800 -32400"},
            {" 2006-12-06 ", "1165363200 0", "1165381200 18000"},
            {"2006-12-06  13:18:29", "1165411109 0", "1165429109 18000"},
            {"2006-12-06 13:18:29 ", "1165411109 0", "1165429109 18000"},
            {"dec 6 2006", "1165363200 0", "1165381200 18000"},
            {"DEC 6 2006", "1165363200 0", "1165381200 18000"},
            {"Sat Dec 6 2006", "ERR:invalid date: 'Sat Dec 6 2006'", "ERR:invalid date: 'Sat Dec 6 2006'"},
            {"Xyz Dec 6 2006", "ERR:invalid date: 'Xyz Dec 6 2006'", "ERR:invalid date: 'Xyz Dec 6 2006'"},
            {"Wed Dec 7 13:18:29 2006", "1165497509 0", "1165515509 18000"},
            {"2006-12-06 13:18:29 UTC", "1165411109 0", "1165411109 0"},
            {"2006-12-06 13:18:29 GMT", "1165411109 0", "1165411109 0"},
            {"2006-12-06 13:18:29 gmt", "ERR:invalid date: '2006-12-06 13:18:29 gmt'", "ERR:invalid date: '2006-12-06 13:18:29 gmt'"},
            {"2006-12-06 13:18:29 utc", "ERR:invalid date: '2006-12-06 13:18:29 utc'", "ERR:invalid date: '2006-12-06 13:18:29 utc'"},
            {"2006-12-06 13:18:29 utc+9", "ERR:invalid date: '2006-12-06 13:18:29 utc+9'", "ERR:invalid date: '2006-12-06 13:18:29 utc+9'"},
            {"2006-12-06 13:18:29 UTC+9", "ERR:invalid date: '2006-12-06 13:18:29 UTC+9'", "ERR:invalid date: '2006-12-06 13:18:29 UTC+9'"},
            {"2006-12-06 13:18:29 JST", "ERR:invalid date: '2006-12-06 13:18:29 JST'", "ERR:invalid date: '2006-12-06 13:18:29 JST'"},
            {">2006-12-06", "ERR:invalid date: '>2006-12-06'", "ERR:invalid date: '>2006-12-06'"},
            {"<2006-12-06", "ERR:invalid date: '<2006-12-06'", "ERR:invalid date: '<2006-12-06'"},
            {"2006-12-06 to 2006-12-07", "ERR:invalid date: '2006-12-06 to 2006-12-07'", "ERR:invalid date: '2006-12-06 to 2006-12-07'"},
            {"-3", "ERR:invalid date: '-3'", "ERR:invalid date: '-3'"},
            {"13:18:29Z", "1796303909 0", "1796303909 0"},
            {"2006-12-06 13:18:29Z", "1165411109 0", "1165411109 0"},
            {"2006-12-06T13:18:29 UTC", "1165411109 0", "1165411109 0"},
            {"2006-12-06T13:18:29 +0900", "1165378709 -32400", "1165378709 -32400"},
            {"2006-12-06UTC", "1165363200 0", "1165363200 0"},
            {"2006-12-06 UTC", "1165363200 0", "1165363200 0"},
            {"Dec 6 13:18:29", "1796563109 0", "1796581109 18000"},
            {"Dec 6 13:18", "1796563080 0", "1796581080 18000"},
            {"12/6 13:18", "ERR:'12/6 13:18'", "ERR:'12/6 13:18'"},
            {"12/6/06 13:18", "ERR:'12/6/06 13:18'", "ERR:'12/6/06 13:18'"},
            {"12/6/2006 13:18:29", "ERR:'12/6/2006 13:18:29'", "ERR:'12/6/2006 13:18:29'"},
            {"12/6/06 13:18:29 +0900", "ERR:'12/6/06 13:18:29 +0900'", "ERR:'12/6/06 13:18:29 +0900'"},
            {"12/6/68", "ERR:date exceeds 32 bits: 3121977600", "ERR:date exceeds 32 bits: 3121995600"},
            {"12/6/69", "-2246400 0", "-2228400 18000"},
            {"12/6/99", "944438400 0", "944456400 18000"},
            {"12/6/00", "976060800 0", "976078800 18000"},
            {"12/06/2006", "1165363200 0", "1165381200 18000"},
            {"01/02/2006", "1136160000 0", "1136178000 18000"},
            {"13/02/2006", "ERR:'13/02/2006'", "ERR:'13/02/2006'"},
            {"2/30/2006", "ERR:'2/30/2006'", "ERR:'2/30/2006'"},
            {"Dec 6 13:18:29 2006", "1165411109 0", "1165429109 18000"},
            {"Dec 6 2006 13:18:29", "ERR:'Dec 6 2006 13:18:29'", "ERR:'Dec 6 2006 13:18:29'"},
            {"Dec 6 2006 13:18", "ERR:'Dec 6 2006 13:18'", "ERR:'Dec 6 2006 13:18'"},
            {"Dec 06 2006", "1165363200 0", "1165381200 18000"},
            {"Dec 6 06", "ERR:'Dec 6 06'", "ERR:'Dec 6 06'"},
            {"Dec 6th 2006", "ERR:'Dec 6th 2006'", "ERR:'Dec 6th 2006'"},
            {"Sep 6 2006", "1157500800 0", "1157515200 14400"},
            {"Sept 6 2006", "ERR:'Sept 6 2006'", "ERR:'Sept 6 2006'"},
            {"Wed Dec 6 2006", "ERR:'Wed Dec 6 2006'", "ERR:'Wed Dec 6 2006'"},
            {"Wed Dec 6 13:18:29 2006 +0900", "1165378709 -32400", "1165378709 -32400"},
            {"Wed Dec 6 13:18:29 2006 UTC", "1165411109 0", "1165411109 0"},
            {"Wed, 6 Dec 2006 13:18:29", "1165411109 0", "1165429109 18000"},
            {"Wed, 06 Dec 2006 13:18", "ERR:'Wed, 06 Dec 2006 13:18'", "ERR:'Wed, 06 Dec 2006 13:18'"},
            {"Wed, 06 Dec 2006", "ERR:'Wed, 06 Dec 2006'", "ERR:'Wed, 06 Dec 2006'"},
            {"06 Dec 2006", "ERR:'06 Dec 2006'", "ERR:'06 Dec 2006'"},
            {"6 Dec 2006 13:18:29", "ERR:'6 Dec 2006 13:18:29'", "ERR:'6 Dec 2006 13:18:29'"},
            {"Thu, 06 Dec 2006 13:18:29", "1165411109 0", "1165429109 18000"},
            {"Wed, 06 Dec 2006 13:18:29 UTC", "1165411109 0", "1165411109 0"},
            {"Wed, 06 Dec 2006 13:18:29 GMT", "1165411109 0", "1165411109 0"},
            {"Wed, 06 Dec 2006 13:18:29 EST", "ERR:'Wed, 06 Dec 2006 13:18:29 EST'", "ERR:'Wed, 06 Dec 2006 13:18:29 EST'"},
            {"Wed, 06 Dec 2006 13:18:29 +0900 (JST)", "ERR:'Wed, 06 Dec 2006 13:18:29 +0900 (JST)'", "ERR:'Wed, 06 Dec 2006 13:18:29 +0900 (JST)'"},
            {"2006-12-06 13:18:29 +0900 extra", "ERR:'2006-12-06 13:18:29 +0900 extra'", "ERR:'2006-12-06 13:18:29 +0900 extra'"},
            {"2006-12-06 13:18:29 +900", "ERR:'2006-12-06 13:18:29 +900'", "ERR:'2006-12-06 13:18:29 +900'"},
            {"2006-12-06 13:18:29 +09000", "ERR:'2006-12-06 13:18:29 +09000'", "ERR:'2006-12-06 13:18:29 +09000'"},
            {"2006-12-06 13:18:29 +0960", "1165375109 -36000", "1165375109 -36000"},
            {"2006-12-06 13:18:29 +0959", "1165375169 -35940", "1165375169 -35940"},
            {"2006-12-06 13:18:29 -0000", "1165411109 0", "1165411109 0"},
            {"2006-12-06 13:18:29 +0000", "1165411109 0", "1165411109 0"},
            {"2006-12-06 13:18:29+0900", "1165378709 -32400", "1165378709 -32400"},
            {"2006-12-06 13:18:29-0900", "1165443509 32400", "1165443509 32400"},
            {"2006-12-06+0900", "1165330800 -32400", "1165330800 -32400"},
            {"Dec 6 2006+0900", "1165330800 -32400", "1165330800 -32400"},
            {"2006-12-06 1:2:3", "1165366923 0", "1165384923 18000"},
            {"2006-12-06 01:02:03", "1165366923 0", "1165384923 18000"},
            {"2006-12-06 1:02", "1165366920 0", "1165384920 18000"},
            {"2006-12-06 13:18:29:11", "ERR:'2006-12-06 13:18:29:11'", "ERR:'2006-12-06 13:18:29:11'"},
            {"2006-12-06 13:18:29.", "ERR:'2006-12-06 13:18:29.'", "ERR:'2006-12-06 13:18:29.'"},
            {"1:18:29", "1796260709 0", "1796278709 18000"},
            {"01:18", "1796260680 0", "1796278680 18000"},
            {"2006-12-06 13:18:29 +0900 +0900", "ERR:'2006-12-06 13:18:29 +0900 +0900'", "ERR:'2006-12-06 13:18:29 +0900 +0900'"},
            {"-2006-12-06", "ERR:'-2006-12-06'", "ERR:'-2006-12-06'"},
            {"+2006-12-06", "ERR:'+2006-12-06'", "ERR:'+2006-12-06'"},
            {"2006 12 06", "ERR:'2006 12 06'", "ERR:'2006 12 06'"},
            {"2006/12/06", "ERR:'2006/12/06'", "ERR:'2006/12/06'"},
            {"2006.12.06", "ERR:'2006.12.06'", "ERR:'2006.12.06'"},
            {"06/12/2006 13:18", "ERR:'06/12/2006 13:18'", "ERR:'06/12/2006 13:18'"},
            {"2006-12-06 13:18:29 +1400", "1165360709 -50400", "1165360709 -50400"},
            {"2006-12-06 13:18:29 -1200", "1165454309 43200", "1165454309 43200"},
            {"2006-12-06 13:18:29 -1201", "ERR:impossible time zone offset: 43260", "ERR:impossible time zone offset: 43260"},
            {"12/6/2006 +0900", "1165330800 -32400", "1165330800 -32400"},
            {"2006-12-06 13:18:29 UTC UTC", "ERR:'2006-12-06 13:18:29 UTC UTC'", "ERR:'2006-12-06 13:18:29 UTC UTC'"},
            {"YESTERDAY", "ERR:'YESTERDAY'", "ERR:'YESTERDAY'"},
            {"Now", "ERR:'Now'", "ERR:'Now'"},
            {"TODAY", "ERR:'TODAY'", "ERR:'TODAY'"},
            {"now +0900", "ERR:'now +0900'", "ERR:'now +0900'"},
            {"today +0900", "ERR:'today +0900'", "ERR:'today +0900'"},
            {"yesterday 13:18", "ERR:'yesterday 13:18'", "ERR:'yesterday 13:18'"},
            {"today 13:18", "ERR:'today 13:18'", "ERR:'today 13:18'"},
            {"2006-12-06 13:18:29 +09:00", "ERR:'2006-12-06 13:18:29 +09:00'", "ERR:'2006-12-06 13:18:29 +09:00'"},
            {"1700000000 0 ", "1700000000 0", "1700000000 0"},
            {"1700000000  0", "ERR:'1700000000  0'", "ERR:'1700000000  0'"},
            {" 1700000000 0", "1700000000 0", "1700000000 0"},
            {"1700000000 00", "1700000000 0", "1700000000 0"},
            {"1700000000 +0", "1700000000 0", "1700000000 0"},
            {"1700000000 -0", "1700000000 0", "1700000000 0"},
            {"1_000 0", "1000 0", "1000 0"},
            {"0x10 0", "ERR:'0x10 0'", "ERR:'0x10 0'"},
            {"1e3 0", "ERR:'1e3 0'", "ERR:'1e3 0'"},
        };

    private static String parseText(String in, String zone) {
        try {
            HgDates.Parsed p = HgDates.parse(in, ZoneId.of(zone), NOW);
            return p.unixSeconds() + " " + p.offsetSeconds();
        } catch (HgInputException e) {
            return "ERR:" + e.getMessage();
        }
    }

    private static boolean sameResult(String want, String got, String input) {
        if (!want.startsWith("ERR:")) {
            return want.equals(got);
        }
        String w = want.substring(4);
        if (w.startsWith("'")) {
            return got.equals("ERR:invalid date: '" + input.strip().replace("\n", "\n") + "'") || got.startsWith("ERR:invalid date: '");
        }
        return got.equals("ERR:" + w);
    }

    @Test
    void T3_관찰한_입력_표는_UTC_와_뉴욕에서_hg_debugdate_와_같다() {
        List<String> wrong = new ArrayList<>();
        for (String[] r : OBSERVED) {
            String utc = parseText(r[0], "UTC");
            if (!sameResult(r[1], utc, r[0])) {
                wrong.add("UTC " + r[0] + " 기대 " + r[1] + " 실제 " + utc);
            }
            String ny = parseText(r[0], "America/New_York");
            if (!sameResult(r[2], ny, r[0])) {
                wrong.add("NY " + r[0] + " 기대 " + r[2] + " 실제 " + ny);
            }
        }
        assertThat(OBSERVED.length).isGreaterThan(150);
        assertThat(wrong).isEmpty();
    }

    @Test
    void T3_now_today_yesterday_는_소문자만_받고_시계와_지역의_자정을_쓴다() {
        assertThat(parseText("now", "UTC")).isEqualTo("1796290495 0");
        assertThat(parseText("today", "UTC")).isEqualTo("1796256000 0");
        assertThat(parseText("yesterday", "UTC")).isEqualTo("1796169600 0");
        assertThat(parseText("today", "America/New_York")).isEqualTo("1796274000 18000");
        assertThat(parseText("now", "America/New_York")).isEqualTo("1796290495 18000");
        for (String bad : new String[] {"Now", "TODAY", "YESTERDAY", "tomorrow", "now +0900", "today 13:18"}) {
            assertThat(parseText(bad, "UTC")).as(bad).startsWith("ERR:invalid date");
        }
    }

    @Test
    void T3_정답_dates_parse_294건은_모두_같다() throws Exception {
        List<Object> rows = Json.list(Json.map(S16Expected.map("dates")).get("parse"));
        List<String> wrong = new ArrayList<>();
        for (Object o : rows) {
            Map<String, Object> c = Json.map(o);
            String in = Json.str(c.get("in"));
            String tz = Json.str(c.get("tz"));
            String got = parseText(in, tz);
            if (c.get("result") != null) {
                List<Object> res = Json.list(c.get("result"));
                String want = res.get(0) + " " + res.get(1);
                if (!want.equals(got)) {
                    wrong.add(tz + " '" + in + "' 기대 " + want + " 실제 " + got);
                }
            } else {
                String msg = Json.str(c.get("msg")).replace("hg: parse error: ", "");
                if (!got.equals("ERR:" + msg)) {
                    wrong.add(tz + " '" + in + "' 기대 오류 " + msg + " 실제 " + got);
                }
            }
        }
        assertThat(rows).hasSize(294);
        assertThat(wrong).isEmpty();
    }

    @Test
    void T3_무작위_글은_입력_오류_말고는_예외가_없다() {
        String[] atoms = {"2006", "-", "12", "06", " ", ":", "13", "18", "29", "T", "Z", "+0900", "-0530", "Dec", "Wed", ",", "/", "UTC",
            "GMT", "now", "today", "1700000000", "0", ".", "99999999999999999999", "é", "١", "_", "+", "24", "60", "\t"};
        Random rnd = new Random(5L);
        long t0 = System.nanoTime();
        for (int i = 0; i < 20_000; i++) {
            StringBuilder sb = new StringBuilder();
            int n = 1 + rnd.nextInt(10);
            for (int k = 0; k < n; k++) {
                sb.append(atoms[rnd.nextInt(atoms.length)]);
            }
            try {
                HgDates.parse(sb.toString(), ZoneId.of("America/New_York"), NOW);
            } catch (HgInputException expected) {
                // an invalid date
            } catch (RuntimeException e) {
                throw new AssertionError("뜻밖의 예외: " + sb + " -> " + e, e);
            }
        }
        assertThat((System.nanoTime() - t0) / 1_000_000_000L).as("초").isLessThan(30);
    }
}
