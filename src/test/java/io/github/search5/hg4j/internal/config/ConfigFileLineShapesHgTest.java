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

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.HgRecording;
import vectors.SafeFiles;

/**
 * Compares the line shapes of a config file (hgrc) with real {@code hg config}: leading form feed, vertical tab, spaces, tabs and their combinations, line endings {@code \n}, {@code \r\n},
 * a lone {@code \r}, and a BOM. The same file is given to hg through {@code HGRCPATH} and to {@link ConfigLoader#load}; success or failure, the value table and the error text
 * (with the file path removed) must be identical. The reference answers are recorded in {@code hg-recordings/config-file-line-shapes.jsonl.xz}
 * (see {@link HgRecording}; set {@code HG4J_HG_LIVE=1} to record again). The test needs either a real hg or the recording.
 */
class ConfigFileLineShapesHgTest {
    private static final String BASE = "[ui]\nusername = a\n";

    private static List<String[]> scenes() {
        List<String[]> all = new ArrayList<>();
        String[][] lead = {
            {"FF", "\014"}, {"VT", "\013"}, {"SP", " "}, {"TAB", "\t"}, {"FFSP", "\014 "}, {"SPFF", " \014"}, {"VTFF", "\013\014"},
            {"FS", "\034"}, {"NEL", "\302\205"}, {"NBSP", "\302\240"}, {"CR", "\r"}, {"LF-FF", "\n\014"},
        };
        for (String[] l : lead) {
            String c = l[1];
            String n = l[0];
            all.add(new String[] {n + "-after-value", BASE + c + "b\n"});
            all.add(new String[] {n + "-alone-then-item", BASE + c + "\nx=y\n"});
            all.add(new String[] {n + "-after-blank", BASE + "\n" + c + "b\n"});
            all.add(new String[] {n + "-after-comment", BASE + "# c\n" + c + "b\n"});
            all.add(new String[] {n + "-before-comment", BASE + c + "# c\nz = 1\n"});
            all.add(new String[] {n + "-cont-then-comment", BASE + " b\n# c\n" + c + "d\n"});
            all.add(new String[] {n + "-section-line-first", c + "[ui]\nusername = a\n"});
            all.add(new String[] {n + "-item-first", c + "x = 1\n"});
            all.add(new String[] {n + "-before-section", BASE + c + "[x]\nk=1\n"});
            all.add(new String[] {n + "-before-include", BASE + c + "%include x.rc\n"});
            all.add(new String[] {n + "-after-section-hdr", "[ui]\n" + c + "b\nusername=a\n"});
            all.add(new String[] {n + "-ws-line-then-item", BASE + c + "\nb\n"});
            all.add(new String[] {n + "-ws-line-in-cont", BASE + " x\n" + c + "\n y\n"});
            all.add(new String[] {n + "-mid-key", BASE + "x" + c + "y = 1\n"});
            all.add(new String[] {n + "-before-hash", BASE + c + "#c\n"});
            all.add(new String[] {n + "-after-unset", BASE + "%unset username\n" + c + "b\n"});
            all.add(new String[] {n + "-after-bad-line", BASE + "bad\n" + c + "b\n"});
            all.add(new String[] {n + "-after-new-section", BASE + "[x]\n" + c + "b\n"});
            all.add(new String[] {n + "-empty-value-cont", "[ui]\nusername =\n" + c + "b\n"});
            all.add(new String[] {n + "-key-edge", "[ui]\n" + c + "\nusername = a\n"});
            all.add(new String[] {n + "-val-trailing", "[ui]\nusername = a" + c + "\nk = 1\n"});
            all.add(new String[] {n + "-key-leading-eq", "[ui]\nusername = a\n" + c + "= x\n"});
        }
        all.add(new String[] {"crlf", BASE + "k = 1\r\n"});
        all.add(new String[] {"crlf-cont", BASE + "\r\n b\r\n"});
        all.add(new String[] {"cr-only", BASE + "k = 1\rj = 2\n"});
        all.add(new String[] {"cr-only-all", "[ui]\rusername = a\rk = 1\r"});
        all.add(new String[] {"cr-cont", BASE + "k = 1\r b\r"});
        all.add(new String[] {"cr-cr-lf", BASE + "k = 1\r\r\n j = 2\n"});
        all.add(new String[] {"lf-cr-cont", BASE + "k = 1\n\r b\n"});
        all.add(new String[] {"cr-mid-item", BASE + "x\ry = 1\n"});
        all.add(new String[] {"cr-in-value", BASE + "k = a\rb\n"});
        all.add(new String[] {"cr-comment", BASE + "# c\rk = 1\n"});
        all.add(new String[] {"cr-section", "[ui]\rusername = a\r[x]\rk=1\r"});
        all.add(new String[] {"bom", "\357\273\277" + BASE});
        all.add(new String[] {"bom-ws", "\357\273\277  x\n"});
        all.add(new String[] {"bom-twice", "\357\273\277\357\273\277" + BASE});
        all.add(new String[] {"bom-ff", "\357\273\277\014" + BASE});
        all.add(new String[] {"bom-comment", "\357\273\277# c\n" + BASE});
        all.add(new String[] {"bom-line2", BASE + "\357\273\277k = 1\n"});
        all.add(new String[] {"bom-cr", "\357\273\277[ui]\rusername = a\r"});
        all.add(new String[] {"ff-blank-first", "\014\n" + BASE});
        all.add(new String[] {"ws-blank-first", "\014 \013\t\n" + BASE});
        all.add(new String[] {"sp-first-line", " x\n" + BASE});
        all.add(new String[] {"ff-last-no-lf", BASE + "\014b"});
        all.add(new String[] {"ff-only", "\014"});
        all.add(new String[] {"ff-between-values", "[ui]\nusername = a\n\014b\n\014c\nk = 1\n\013d\n"});
        all.add(new String[] {"ff-cont-chain", "[ui]\nusername = a\n b\n\014c\n\013d\n \te\n"});
        all.add(new String[] {"ff-cont-strip", "[ui]\nusername = a\n\014 b \014\n"});
        return all;
    }

    private static String script(String content) {
        StringBuilder sb = new StringBuilder("HGRCPATH=<file>; file(latin1 hex)=");
        for (byte b : content.getBytes(StandardCharsets.ISO_8859_1)) {
            sb.append(String.format("%02x", b & 0xff));
        }
        return sb.append("; hg config -> rc, stdout, stderr").toString();
    }

    private static String latin1(String content) {
        return new String(content.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.ISO_8859_1);
    }

    private static Map<String, Object> viaHg(Path dir, String content) throws Exception {
        Path f = dir.resolve("t.rc");
        Files.write(f, content.getBytes(StandardCharsets.ISO_8859_1));
        ProcessBuilder pb = new ProcessBuilder("bash", "-c", "ulimit -v 4000000; exec /usr/bin/hg config")
                .directory(dir.toFile());
        pb.environment().put("HGRCPATH", f.toString());
        pb.environment().put("HGPLAIN", "1");
        pb.environment().put("LC_ALL", "C");
        pb.environment().put("HOME", dir.resolve("home").toString());
        pb.environment().put("XDG_CACHE_HOME", dir.resolve("xc").toString());
        pb.environment().remove("XDG_CONFIG_HOME");
        pb.environment().remove("HGRC");
        Process p = pb.start();
        p.getOutputStream().close();
        byte[] out = p.getInputStream().readAllBytes();
        byte[] err = p.getErrorStream().readAllBytes();
        if (!p.waitFor(60, TimeUnit.SECONDS)) {
            p.destroyForcibly();
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("rc", (long) p.exitValue());
        m.put("out", new String(out, StandardCharsets.ISO_8859_1).replace(dir.toString(), "D"));
        m.put("err", new String(err, StandardCharsets.ISO_8859_1).replace(dir.toString(), "D"));
        return m;
    }

    /** Our result, rendered in the output shape of hg ({@code section.name=value}, sections in order of first appearance). */
    private static Map<String, Object> viaUs(Path dir, String content) throws IOException {
        Path f = dir.resolve("t.rc");
        Files.write(f, content.getBytes(StandardCharsets.ISO_8859_1));
        Map<String, Object> m = new LinkedHashMap<>();
        try {
            ConfigSet set = ConfigLoader.load(Map.of("HGRCPATH", f.toString(), "HOME", dir.resolve("home").toString()), null).config();
            StringBuilder sb = new StringBuilder();
            for (String sec : set.sections().stream().sorted((a, b) -> Long.compare(firstOrder(set, a), firstOrder(set, b))).toList()) {
                for (String n : set.names(sec)) {
                    sb.append(sec).append('.').append(n).append('=').append(set.get(sec, n).replace("\n", "\\n")).append('\n'); // hg config shows a newline inside a value as the two characters backslash and n
                }
            }
            m.put("rc", sb.length() == 0 ? 1L : 0L); // hg config exits with 1 when there is no value to show
            m.put("out", sb.toString());
            m.put("err", "");
        } catch (RepoFormatException e) {
            m.put("rc", 255L);
            m.put("out", "");
            m.put("err", e.getMessage().replace(f.toString(), "D/t.rc") + "\n");
        }
        // we read as UTF-8, so characters are turned back into bytes to match the byte output of hg (carried as ISO-8859-1)
        for (String k : List.of("out", "err")) {
            m.put(k, new String(((String) m.get(k)).getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1));
        }
        return m;
    }

    private static long firstOrder(ConfigSet set, String sec) {
        long min = Long.MAX_VALUE;
        for (String n : set.names(sec)) {
            min = Math.min(min, set.entry(sec, n).order());
        }
        return min;
    }

    @Test
    void configFileLinesAreReadLikeTheRealHg() throws Exception {
        HgRecording rec = HgRecording.open("config-file-line-shapes", "/usr/bin/hg");
        Assumptions.assumeTrue(rec.hgAvailable() || rec.hasRecordings(), "hg 도 녹화도 없음");
        Path dir = SafeFiles.newTempDir("cfg-lines-");
        List<String> diffs = new ArrayList<>();
        try {
            Files.createDirectories(dir.resolve("home"));
            for (String[] c : scenes()) {
                Map<String, Object> theirs = rec.obtain("cfg:" + c[0], script(c[1]), () -> viaHg(dir, c[1]));
                Map<String, Object> ours = viaUs(dir, c[1]);
                // the notice hg appends at the end is not produced here: only success or failure, the value table and the error text are compared
                if (!String.valueOf(theirs.get("rc")).equals(String.valueOf(ours.get("rc"))) || !String.valueOf(theirs.get("out")).equals(String.valueOf(ours.get("out")))
                        || !String.valueOf(theirs.get("err")).equals(ours.get("err"))) {
                    diffs.add("[" + c[0] + "] hg=" + show(theirs) + " ours=" + show(ours));
                }
            }
            rec.flush(true);
            System.out.println(rec.summary());
            rec.notices().forEach(System.out::println);
        } finally {
            SafeFiles.deleteTree(dir);
        }
        assertThat(diffs).as("실제 hg 와 다르게 읽은 설정 파일").isEmpty();
        assertThat(rec.mismatches()).as("녹화와 실제 hg 가 다른 장면").isEmpty();
    }

    private static String show(Map<String, Object> m) {
        return (m.get("rc") + " " + m.get("out") + "|" + m.get("err")).replace("\n", "\\n").replace("\014", "\\f").replace("\013", "\\v");
    }
}
