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
package io.github.search5.hg4j.internal.lfs;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.HgRecording;
import vectors.Json;
import vectors.SafeFiles;

/**
 * Compares the text syntax of {@code .hglfs} (sections, entries, comments, whitespace, continuation lines, line
 * endings, BOM, repeated entries, malformed lines) with a real hg used as a black box. After committing
 * {@code a.py}, {@code b.bin} and {@code .hglfs} itself, the set of files hg stores as LFS and whether the commit
 * fails must both agree with {@link LfsTrack}.
 *
 * <p>The hg answers are replayed from the recording {@code hg-recordings/lfs-hglfs-syntax.jsonl.xz} through
 * {@link HgRecording}; setting {@code HG4J_HG_LIVE=1} re-records it.
 */
class LfsHglfsSyntaxHgTest {
    private static final String[][] CASES = {
        {"basic", "[track]\n**.py = size(\">0\")\n"},
        {"basic-all", "[track]\n**.py = all()\n"},
        {"comment-hash", "# c\n[track]\n# x\n**.py = all()\n"},
        {"comment-semi", "; c\n[track]\n; x\n**.py = all()\n"},
        {"indent-cont", "[track]\n**.py = size(\">0\"\n   )\n"},
        {"indent-cont2", "[track]\n**.py = all() and\n   size(\">0\")\n"},
        {"indent-first", "  [track]\n**.py = all()\n"},
        {"indent-item", "[track]\n **.py = all()\n"},
        {"blank-then-cont", "[track]\n**.py = all() and\n\n   size(\">0\")\n"},
        {"comment-then-cont", "[track]\n**.py = all() and\n# c\n   size(\">0\")\n"},
        {"noeq", "[track]\n**.py\n"},
        {"noeq2", "[track]\n**.py all()\n"},
        {"colon", "[track]\n**.py : all()\n"},
        {"colon2", "[track]\n**.py: all()\n"},
        {"item-before-section", "**.py = all()\n[track]\n"},
        {"sect-trailing", "[track] junk\n**.py = all()\n"},
        {"sect-bad", "[track\n**.py = all()\n"},
        {"sect-empty", "[]\n**.py = all()\n[track]\n"},
        {"sect-bracket", "[tr[ack]\n**.py = all()\n"},
        {"other-sect", "[foo]\n**.py = all()\n"},
        {"other-sect-bad", "[foo]\nbad line\n[track]\n**.py = all()\n"},
        {"eq-first", "[track]\n= all()\n"},
        {"eq-first2", "[track]\n=\n"},
        {"eq-nospace", "[track]\n**.py=all()\n"},
        {"eq-tab", "[track]\n**.py\t=\tall()\n"},
        {"empty-val", "[track]\n**.py =\n"},
        {"key-trailing-ws", "[track]\n**.py   =   all()   \n"},
        {"dupe", "[track]\n**.py = none()\n**.py = all()\n"},
        {"dupe-order", "[track]\n**.py = none()\n**.py = all()\n**.bin = all()\n"},
        {"dupe-sect", "[track]\n**.py = none()\n[x]\na=b\n[track]\n**.py = all()\n"},
        {"unset", "[track]\n**.py = all()\n%unset **.py\n"},
        {"percent", "[track]\n%foo\n**.py = all()\n"},
        {"include-missing", "%include nonexist\n[track]\n**.py = all()\n"},
        {"cr-only", "[track]\r**.py = all()\r"},
        {"crlf", "[track]\r\n**.py = all()\r\n"},
        {"bom", "\357\273\277[track]\n**.py = all()\n"},
        {"blank-ws-line", "[track]\n   \n**.py = all()\n"},
        {"tab-blank", "[track]\n\t\n**.py = all()\n"},
        {"first-indented-comment", "[track]\n  # c\n**.py = all()\n"},
        {"first-char-hash-item", "[track]\n#**.py = all()\n"},
        {"key-with-space", "[track]\npath:a b = all()\n"},
        {"key-space-bad", "[track]\n**.py x = all()\n"},
        {"eq-in-val", "[track]\n**.py = size(\"=5\")\n"},
        {"val-quoted-eq", "[track]\n\"**.p=y\" = all()\n"},
        {"sect-upper", "[TRACK]\n**.py = all()\n"},
        {"sect-space", "[ track ]\n**.py = all()\n"},
        {"sect-tail-bracket", "[track]]\n**.py = all()\n"},
        {"sect-ws-before-eq", "[track]\n**.py\n = all()\n"},
        {"cont-after-sect", "[track]\n   x\n**.py = all()\n"},
        {"nul", "[track]\n**.py = all()\000\n"},
        {"empty", ""},
        {"only-ws", "  \n\n"},
        {"cr-in-section-line", "[track]\r\n**.py = all()\n"},
        {"cr-mid-item", "[track]\n**.py = all()\r**.bin = all()\n"},
        {"cr-cr-lf", "[track]\r\r\n**.py = all()\n"},
        {"lf-cr", "[track]\n\r**.py = all()\n"},
        {"cr-end-no-lf", "[track]\n**.py = all()\r"},
        {"cr-cont", "[track]\n**.py = all() and\r   size(\">0\")\n"},
        {"cr-comment", "[track]\n# c\r**.py = all()\n"},
        {"cr-bin-mid", "[track]\n**.py = all()\r**.bin = none()\n"},
        {"ff", "[track]\n**.py = all()\014**.bin = all()\n"},
        {"vt", "[track]\n**.py = all()\013**.bin = all()\n"},
        {"fs", "[track]\n**.py = all()\034**.bin = all()\n"},
        {"nel-latin1", "[track]\n**.py = all()\205**.bin = all()\n"},
        {"nel-utf8", "[track]\n**.py = all()\302\205**.bin = all()\n"},
        {"ls-utf8", "[track]\n**.py = all()\342\200\250**.bin = all()\n"},
        {"cr-sect-trail", "[track]\r**.py = all()\n"},
        {"sect-cr-garbage", "[track]\rjunk\n**.py = all()\n"},
        {"item-cr-only-file", "**.py = all()\r"},
        {"include-exist", "%include a.py\n[track]\n**.py = all()\n"},
        {"unset-ws", "[track]\n**.py = all()\n%unset   **.py   \n**.bin = all()\n"},
        {"lastcont-ws", "[track]\n**.py = all()\n   \n   \n"},
        {"cont-ws-only", "[track]\n**.py = all()\n \t \n**.bin = all()\n"},
        {"val-leading-cont-empty", "[track]\n**.py =\n   all()\n"},
        {"cont-tab", "[track]\n**.py = all() or\n\tnone()\n"},
        {"cont-after-comment-indented", "[track]\n**.py = all()\n  # x\n"},
        {"sect-nonascii", "[tr\303\244ck]\n**.py = all()\n"},
        {"sect-bracket2", "[[track]\n**.py = all()\n"},
        {"sect-spaces-key", "[track]\n**.py   = all()\n"},
        {"key-leading-eq-ok", "[track]\n**=.py = all()\n"},
        {"key-ends-dollar", "[track]\n**.py = all()\n[track]\n**.bin = all()\n"},
        {"cont-line-eq", "[track]\n**.py = all()\n   = x\n"},
        {"dupe-order-sensitive", "[track]\n**.py = all()\n** = all()\n**.py = none()\n"},
        {"dupe-order-sensitive2", "[track]\n**.py = none()\n** = all()\n**.py = all()\n"},
        {"dupe-across-sect", "[track]\n**.py = all()\n** = all()\n[x]\na=b\n[track]\n**.py = none()\n"},
        {"crcrlf-cont", "[track]\n**.py = all() and\r\r\n   size(\">0\")\n"},
        {"crlf-cont", "[track]\n**.py = all() and\r\n   size(\">0\")\n"},
        {"lfcr-cont", "[track]\n**.py = all() and\n\r   size(\">0\")\n"},
        {"bom-comment", "\357\273\277# c\n[track]\n**.py = all()\n"},
        {"bom-item", "\357\273\277**.py = all()\n[track]\n"},
        {"bom-line2", "[track]\n\357\273\277**.py = all()\n"},
        {"bom-twice", "\357\273\277\357\273\277[track]\n**.py = all()\n"},
        {"ff-blank", "[track]\n**.py = all()\n\014\n**.bin = all()\n"},
        {"nbsp-blank", "[track]\n**.py = all()\n\302\240\n**.bin = all()\n"},
        {"ff-indent-cont", "[track]\n**.py = all()\n\014  \n"},
        {"ff-indent", "[track]\n**.py = all() or\n\014none()\n"},
        {"key-trail-ff", "[track]\n**.py\014= all()\n"},
        {"sect-after-cont", "[track]\n**.py = all() and\n   size(\">0\")\n[x]\na=b\n"},
        {"two-eq-key", "[track]\n**.py == all()\n"},
        {"empty-key-ws", "[track]\n   = all()\n"},
        {"sect-name-eq", "[track=x]\n**.py = all()\n"},
        {"sect-close-late", "[a]b]\n**.py = all()\n"},
        {"val-cont-then-comment", "[track]\n**.py = all()\n# c\n   or none()\n"},
        {"semi-in-val", "[track]\n**.py = all() ; none\n"},
        {"hash-in-val", "[track]\n**.py = all() # x\n"},
        {"key-hash-mid", "[track]\n**.p#y = all()\n"},
        {"sect-case", "[Track]\n**.py = all()\n"},
        {"track-twice-empty", "[track]\n[track]\n**.py = all()\n"},
        {"cr-bom", "\357\273\277[track]\r**.py = all()\r"},
        {"orderB", "[track]\n**.py = none()\n** = all()\n"},
        {"orderA", "[track]\n** = all()\n**.py = none()\n"},
        {"orderC", "[track]\n**.py = none()\n**.bin = all()\n** = none()\n"},
        {"orderD", "[track]\n** = none()\n**.bin = all()\n"},
        {"orderE", "[track]\n**.bin = all()\n** = none()\n"},
        {"orderF", "[track]\npath:a.py = none()\n**.py = all()\n"},
        {"orderG", "[track]\n**.py = all()\npath:a.py = none()\n"},
        {"dupeH", "[track]\n**.py = all()\n**.bin = none()\n**.py = none()\n**=all()\n"},
        {"dupeI", "[track]\n** = all()\n**.py = none()\n** = all()\n"},
        {"dupeJ", "[track]\n**.py = none()\n** = all()\n**.py = none()\n"},
        {"dupeK", "[track]\n** = all()\n**.py = none()\n** = none()\n"},
        // %include is rejected whatever its target (item 4401): an existing file, a directory, a missing file, relative and absolute paths, and any line position
        {"inc-exist-rel", "%include a.py\n[track]\n**.py = all()\n"},
        {"inc-hgrc-rel", "%include .hg/hgrc\n[track]\n**.py = all()\n"},
        {"inc-exist-abs", "%include /etc/passwd\n[track]\n**.py = all()\n"},
        {"inc-devnull", "%include /dev/null\n[track]\n**.py = all()\n"},
        {"inc-dir-rel", "%include .hg\n[track]\n**.py = all()\n"},
        {"inc-dir-abs", "%include /tmp\n[track]\n**.py = all()\n"},
        {"inc-dir-dot", "%include .\n[track]\n**.py = all()\n"},
        {"inc-missing-abs", "%include /nonexistent/x\n[track]\n**.py = all()\n"},
        {"inc-dotdot", "%include ../outside.rc\n[track]\n**.py = all()\n"},
        {"inc-empty", "%include\n[track]\n**.py = all()\n"},
        {"inc-empty-sp", "%include   \n[track]\n**.py = all()\n"},
        {"inc-tilde", "%include ~/h.rc\n[track]\n**.py = all()\n"},
        {"inc-dollar", "%include $HOME/h.rc\n[track]\n**.py = all()\n"},
        {"inc-self", "%include .hglfs\n[track]\n**.py = all()\n"},
        {"inc-in-cont", "[track]\n**.py = all()\n %include a.py\n"},
        {"inc-in-section", "[track]\n%include nonexist\n**.py = all()\n"},
        {"inc-after-items", "[track]\n**.py = all()\n%include nonexist\n"},
        {"inc-trailing-ws", "%include nonexist   \n[track]\n**.py = all()\n"},
        {"inc-upper", "%INCLUDE nonexist\n[track]\n**.py = all()\n"},
        {"inc-nospace", "%includex\n[track]\n**.py = all()\n"},
        {"inc-tab", "%include\tnonexist\n[track]\n**.py = all()\n"},
        {"inc-quoted", "%include \"nonexist\"\n[track]\n**.py = all()\n"},
        {"inc-only", "%include a.py\n"},
        // Quoted words and escapes in the key position (item 4401)
        {"qkey", "[track]\n\"**.py\" = all()\n"},
        {"qkey-eq", "[track]\n\"**.p=y\" = all()\n"},
        {"qkey-esc", "[track]\n\"**.\\x70y\" = all()\n"},
        {"qkey-sp", "[track]\n\"path:a b\" = all()\n"},
        {"qkey-single", "[track]\n'**.py' = all()\n"},
        {"qkey-star", "[track]\n\"**\" = all()\n"},
        {"qkey-partial", "[track]\n\"**\".py = all()\n"},
        {"qkey-unterminated", "[track]\n\"**.py = all()\n"},
        {"qkey-empty", "[track]\n\"\" = all()\n"},
        {"qkey-bs-quote", "[track]\n\"**.\\\"py\" = all()\n"},
        {"qkey-bs-end", "[track]\n\"**.py\\\" = all()\n"},
        {"qkey-bs-bs", "[track]\n\"**.py\\\\\" = all()\n"},
        {"qkey-hash", "[track]\n\"**.p#y\" = all()\n"},
        {"qkey-semi", "[track]\n\"**.p;y\" = all()\n"},
        {"qkey-bin", "[track]\n\"**.bin\" = all()\n"},
        {"qkey-a-star", "[track]\n\"a*\" = all()\n"},
        {"qkey-dollar", "[track]\n\"**.p$y\" = all()\n"},
        {"qkey-nl-esc", "[track]\n\"**.\\ny\" = all()\n"},
        {"qkey-glob", "[track]\n\"glob:**.py\" = all()\n"},
        {"qkey-path", "[track]\n\"path:a.py\" = all()\n"},
        {"qkey-space-in", "[track]\n\"**.py \" = all()\n"},
        {"qval", "[track]\n**.py = \"all()\"\n"},
        {"qkey-sq-esc", "[track]\n'**.\\x70y' = all()\n"},
        {"qkey-r-prefix", "[track]\nr\"**.py\" = all()\n"},
        {"qkey-re", "[track]\nre:\"**.py\" = all()\n"},
        {"qkey-both-quoted", "[track]\n\"**.bin\"=\"all()\"\n"},
        {"qkey-trailing", "[track]\n\"**.py\" x = all()\n"},
        {"qkey-octal", "[track]\n\"**.\\160y\" = all()\n"},
        {"qkey-octal-short", "[track]\n\"**.\\0y\" = all()\n"},
        {"qkey-octal-max", "[track]\n\"**.\\777y\" = all()\n"},
        {"qkey-8", "[track]\n\"**.\\8y\" = all()\n"},
        {"qkey-x-short", "[track]\n\"**.\\x7\" = all()\n"},
        {"qkey-x-bad", "[track]\n\"**.\\xZZy\" = all()\n"},
        {"qkey-X-upper", "[track]\n\"**.\\X70y\" = all()\n"},
        {"qkey-u", "[track]\n\"**.\\u0070y\" = all()\n"},
        {"qkey-N", "[track]\n\"**.\\N{LATIN SMALL LETTER P}y\" = all()\n"},
        {"qkey-z", "[track]\n\"**.\\zy\" = all()\n"},
        {"qkey-raw-x", "[track]\n**.py = all()\nr\"**.\\x70y\" = none()\n"},
        {"qkey-raw-quote", "[track]\nr\"**.py\\\"\" = all()\n"},
        {"qkey-R-upper", "[track]\nR\"**.py\" = all()\n"},
        {"qkey-u-prefix", "[track]\nu\"**.py\" = all()\n"},
        {"qkey-b-prefix", "[track]\nb\"**.py\" = all()\n"},
        {"qkey-rr", "[track]\nrr\"**.py\" = all()\n"},
        {"qkey-two-strings", "[track]\n\"**.\" \"py\" = all()\n"},
        {"qkey-r-single", "[track]\nr'**.py' = all()\n"},
        {"qkey-sym-then-str", "[track]\nxr\"**.py\" = all()\n"},
        {"qkey-unicode-utf8", "[track]\n\"**.\303\244\" = all()\n"},
        {"qkey-a-escapes", "[track]\n\"**.\\a\\b\\f\\v\\t\\r\" = all()\n"},
        {"qkey-esc-slash", "[track]\n\"**\\/\" = all()\n"},
        {"qkey-cr-bs", "[track]\n\"**.py\\\r\" = all()\n"},
    };

    /** Scenes that determine which characters may appear inside a word: each symbol is placed in the middle of a word in the key position and in the value position. */
    private static List<String[]> allCases() {
        List<String[]> all = new ArrayList<>(List.of(CASES));
        for (char c = 33; c < 127; c++) {
            if (c == '\\' || c == '"' || c == '\'' || c == '=' || c == '#' || c == ';') {
                continue;
            }
            all.add(new String[] {"word-key-" + (int) c, "[track]\n**.a" + c + "b = all()\n"});
            all.add(new String[] {"word-val-" + (int) c, "[track]\n**.py = **.a" + c + "b\n"});
        }
        for (String c : new String[] {"\200", "\377", "\0", "\001", "\037", "\177", "\\", "\\x"}) {
            all.add(new String[] {"word-key-raw-" + c.length() + (int) c.charAt(0), "[track]\n**.a" + c + "b = all()\n"});
            all.add(new String[] {"word-val-raw-" + c.length() + (int) c.charAt(0), "[track]\n**.py = **.a" + c + "b\n"});
        }
        for (String k : new String[] {"path:a:", "path::", "path:a:b", "**:", "**a:b", ":x", "x:", "**.a{b", "path:a{b", "path:a\\b"}) {
            all.add(new String[] {"kind-" + k.replace('\\', 'B'), "[track]\n" + k + " = all()\n"});
            all.add(new String[] {"kindv-" + k.replace('\\', 'B'), "[track]\n**.py = " + k + "\n"});
        }
        all.add(new String[] {"word-key-hash", "[track]\n**.p#y = all()\n"});
        all.add(new String[] {"word-key-semi", "[track]\n**.p;y = all()\n"});
        return all;
    }

    private static final Map<String, byte[]> FILES = new LinkedHashMap<>();

    static {
        FILES.put("a.py", "hello\n".getBytes(StandardCharsets.UTF_8));
        FILES.put("b.bin", "hello\n".getBytes(StandardCharsets.UTF_8));
    }

    private Path tmp;

    @BeforeEach
    void setUp() throws IOException {
        tmp = SafeFiles.newTempDir("s09-hglfs-");
    }

    @AfterEach
    void tearDown() throws IOException {
        if (tmp != null) {
            SafeFiles.deleteTree(tmp);
        }
    }

    private static byte[] bytes(String latin1) {
        return latin1.getBytes(StandardCharsets.ISO_8859_1);
    }

    /** The script text from which the hash of the recording key is derived; if the procedure in {@code viaHg} changes, this text must change with it. */
    private static String recipe(String content) {
        StringBuilder sb = new StringBuilder("hgrc [extensions] lfs=; .hglfs(latin1 hex)=");
        for (byte b : bytes(content)) {
            sb.append(String.format("%02x", b & 0xff));
        }
        sb.append("; a.py=hello; b.bin=hello; hg commit -Aqm c; hg debugdata <file> 0 -> lfs 포인터면 LFS");
        return sb.toString();
    }

    private Map<String, Object> hgDecision(String hg, int n, String content) throws Exception {
        Path repo = tmp.resolve("r" + n);
        assertThat(TestHg.runWith(hg, tmp, "init", repo.toString()).rc()).isZero();
        Files.writeString(repo.resolve(".hg/hgrc"), "[extensions]\nlfs=\n[lfs]\nusercache=" + tmp.resolve("uc") + "\n");
        Files.write(repo.resolve(".hglfs"), bytes(content));
        for (Map.Entry<String, byte[]> f : FILES.entrySet()) {
            Files.write(repo.resolve(f.getKey()), f.getValue());
        }
        Map<String, Object> m = new LinkedHashMap<>();
        if (TestHg.runWith(hg, repo, "commit", "-Aqm", "c").rc() != 0) {
            m.put("lfs", null);
            return m;
        }
        List<Object> lfs = new ArrayList<>();
        for (String name : List.of("a.py", "b.bin", ".hglfs")) {
            if (TestHg.runWith(hg, repo, "debugdata", name, "0").out().startsWith("version https://git-lfs.github.com/spec/v1")) {
                lfs.add(name);
            }
        }
        m.put("lfs", lfs);
        return m;
    }

    private static List<String> viaUs(String content) {
        try {
            LfsTrack t = LfsTrack.compile(bytes(content), null, null);
            List<String> lfs = new ArrayList<>();
            for (Map.Entry<String, byte[]> f : FILES.entrySet()) {
                if (t.isLfs(bytes(f.getKey()), f.getValue().length)) {
                    lfs.add(f.getKey());
                }
            }
            if (t.isLfs(bytes(".hglfs"), content.length())) {
                lfs.add(".hglfs");
            }
            return lfs;
        } catch (RepoFormatException e) {
            return null;
        }
    }

    /** Re-checks the same scenes against the Rust hg 7.2.4 (the recording itself comes from the standard build). */
    @Test
    @Tag("slow")
    void sameDecisionsAsTheRustHg() throws Exception {
        Assumptions.assumeTrue(TestHg.rustAvailable(), "Rust 판 hg 가 없음");
        List<String> diffs = new ArrayList<>();
        int n = 0;
        for (String[] c : allCases()) {
            Object lfs = hgDecision(TestHg.RUST, n++, c[1]).get("lfs");
            List<String> theirs = lfs == null ? null : ((List<?>) lfs).stream().map(String::valueOf).toList();
            List<String> ours = viaUs(c[1]);
            if (theirs == null ? ours != null : !theirs.equals(ours)) {
                diffs.add("[" + c[0] + "] rust=" + theirs + " ours=" + ours);
            }
        }
        assertThat(diffs).as("Rust 판 hg 와 다른 .hglfs").isEmpty();
    }

    @Test
    void sameDecisionsAsTheRealHg() throws Exception {
        HgRecording rec = HgRecording.open("lfs-hglfs-syntax", "/usr/bin/hg");
        Assumptions.assumeTrue(rec.hgAvailable() || rec.hasRecordings(), "hg 도 녹화도 없음");
        List<String> diffs = new ArrayList<>();
        int n = 0;
        for (String[] c : allCases()) {
            int num = n++;
            Object lfs = rec.obtain("hglfs:" + c[0], recipe(c[1]), () -> hgDecision("/usr/bin/hg", num, c[1])).get("lfs");
            List<String> theirs = lfs == null ? null : Json.list(lfs).stream().map(Json::str).toList();
            List<String> ours = viaUs(c[1]);
            if (theirs == null ? ours != null : !theirs.equals(ours)) {
                diffs.add("[" + c[0] + "] hg=" + theirs + " ours=" + ours);
            }
        }
        rec.flush(true);
        System.out.println(rec.summary());
        rec.notices().forEach(System.out::println);
        assertThat(diffs).as("실제 hg 와 다른 .hglfs").isEmpty();
        assertThat(rec.mismatches()).as("녹화와 실제 hg 가 다른 장면").isEmpty();
    }
}
