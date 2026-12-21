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
package io.github.search5.hg4j.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S11 3.1 (read hardening R3b3-16, 17, 19): compares name resolution of edge-case inputs with real hg 7.2 given the same input as a quoted
 * symbol. Covers non-canonical integer forms, decimals longer than 20 digits, names differing only in case, Unicode normalization differences
 * (NFC vs NFD), names containing spaces, leading and trailing whitespace, and hex prefixes. The comparison uses the scope that includes secret
 * changesets rather than the default scope, which matches running hg on the repository host (3.1 R-3).
 */
class S11NameResolutionHgTest {
    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static String hg(Path dir, String... args) throws Exception {
        String[] full = new String[args.length + 2];
        full[0] = "--encoding";
        full[1] = "utf-8";
        System.arraycopy(args, 0, full, 2, args.length);
        TestHg.Out o = TestHg.run(dir, full);
        assertThat(o.rc()).as(String.join(" ", full) + ": " + o.out()).isZero();
        return o.out();
    }

    private static String hgResolve(Path dir, String name) throws Exception {
        String[] full = {"--encoding", "utf-8", "log", "-r", "'" + name.replace("\\", "\\\\").replace("'", "\\'") + "'", "-T", "{node}"};
        TestHg.Out o = TestHg.run(dir, full);
        if (o.rc() == 0) {
            return o.out();
        }
        String m = o.out();
        if (m.contains("ambiguous identifier")) {
            return "AMBIGUOUS";
        }
        if (m.contains("hidden")) {
            return "HIDDEN";
        }
        return "UNKNOWN";
    }

    private static String ours(Hg h, String name) {
        try {
            return h.resolve().setName(name).call().toHex();
        } catch (HgException e) {
            HgErrorKind k = e.kind();
            return k == HgErrorKind.AMBIGUOUS ? "AMBIGUOUS" : k == HgErrorKind.HIDDEN ? "HIDDEN" : "UNKNOWN";
        }
    }

    /**
     * Another face of the intended difference (S11 D-2): when the probe consists only of {@code f} (any case) and exactly one real revision starts
     * with it, hg also treats the virtual working-directory revision (wdir, ffff...) as a candidate and answers AMBIGUOUS, whereas this server has
     * no wdir and resolves to that revision. In that case the expected value is rewritten to that revision.
     */
    private static String withoutWdirAmbiguity(String probe, String want, String allNodes) {
        if (!want.equals("AMBIGUOUS") || !probe.matches("(?i)f{1,40}")) {
            return want;
        }
        List<String> real = new ArrayList<>();
        for (String node : allNodes.trim().split("\n")) {
            if (node.startsWith(probe.toLowerCase())) {
                real.add(node);
            }
        }
        return real.size() == 1 ? real.get(0) : want;
    }

    /** Deliberately builds a repository where the conversion above matters: varies tag commit dates until a tag revision hash starts with {@code f} (the search order is fixed, so it is deterministic). */
    @Test
    void fPrefixWithOneRealNodeIsAmbiguousInHgButUniqueHere() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("nres3");
        try {
            Path dir = work.resolve("r");
            Files.createDirectories(dir);
            hg(dir, "init", ".");
            for (int i = 0; i < 3; i++) {
                Files.writeString(dir.resolve("f" + i), i + "\n");
                hg(dir, "commit", "-A", "-m", "c" + i, "-u", "t", "-d", "0 0");
            }
            String fNode = null;
            for (int t = 1; t <= 400 && fNode == null; t++) {
                hg(dir, "tag", "-r", "1", "T" + t, "-u", "t", "-d", t + " 0");
                String tip = hg(dir, "log", "-r", "tip", "-T", "{node}");
                fNode = tip.startsWith("f") ? tip : null;
            }
            Assumptions.assumeTrue(fNode != null, "f 로 시작하는 해시가 400회 안에 안 나옴");
            String all = hg(dir, "log", "-T", "{node}\n");
            long fCount = all.lines().filter(n -> n.startsWith("f")).count();
            assertThat(fCount).as("f 로 시작하는 실제 개정").isEqualTo(1);
            assertThat(hgResolve(dir, "f")).isEqualTo("AMBIGUOUS");
            try (Hg h = Hg.open(dir, options()).includingSecret()) {
                assertThat(ours(h, "f")).isEqualTo(fNode);
                assertThat(withoutWdirAmbiguity("f", "AMBIGUOUS", all)).isEqualTo(fNode);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void edgeNamesResolveLikeTheRealHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("nres");
        try {
            Path dir = work.resolve("r");
            Files.createDirectories(dir);
            hg(dir, "init", ".");
            for (int i = 0; i < 4; i++) {
                Files.writeString(dir.resolve("f" + i), i + "\n");
                hg(dir, "commit", "-A", "-m", "c" + i, "-u", "t", "-d", "0 0");
            }
            hg(dir, "bookmark", "-r", "1", "Case");
            hg(dir, "bookmark", "-r", "2", "case");
            hg(dir, "bookmark", "-r", "3", "é");
            hg(dir, "bookmark", "-r", "0", "é");
            hg(dir, "bookmark", "-r", "2", "with space");
            // pin the tag commit dates: with the current time the hash differs per run, occasionally starts with f, and would make the f-prefix expectations below flaky
            hg(dir, "tag", "-r", "1", "v 1", "-u", "t", "-d", "1000 0");
            hg(dir, "tag", "-r", "2", "Tag", "-u", "t", "-d", "2000 0");
            List<String> probes = new ArrayList<>(List.of("0", "1", "3", "5", "-1", "-4", "-5", "-6", "00", "000", "007", "-0", "+3", "0x10", "0b1",
                    "99999999999999999999", "123456789012345678901", "123456789012345678901234567890123456789",
                    "99999999999999999999999999999999999999999", " 3", "3 ", "３", "TIP", "Null", "NULL", ".", "tip", "null", "case", "Case",
                    "CASE", "é", "é", "É", "with space", "with  space", "with space ", "v 1", "Tag", "tag", "default", "Default", "@",
                    "a", "b", "e", "f", "0000", "000000000000", "0000000000000000000000000000000000000000", "x~1", "0:3", "tip^", "max(0)"));
            // prefixes of every node (several lengths up to the full 40 characters, plus uppercase and corrupted variants)
            String all = hg(dir, "log", "-T", "{node}\n");
            for (String node : all.trim().split("\n")) {
                for (int len : new int[] {1, 2, 4, 12, 39, 40}) {
                    probes.add(node.substring(0, len));
                }
                probes.add(node.toUpperCase());
                probes.add(node.substring(0, 8).toUpperCase());
                probes.add(node + "0");
                probes.add(node.substring(0, 6) + "g");
            }
            try (Hg h = Hg.open(dir, options()).includingSecret()) {
                List<String> diffs = new ArrayList<>();
                for (String p : probes) {
                    String want = hgResolve(dir, p);
                    String got = ours(h, p);
                    if (want.matches("f{40}")) {
                        want = "UNKNOWN"; // intended difference (S11 D-2): hg resolves all-f names to the virtual working-directory revision (wdir); this server has none and reports unknown
                    }
                    want = withoutWdirAmbiguity(p, want, all);
                    if (!want.equals(got)) {
                        diffs.add("[" + p + "] hg=" + want + " 우리=" + got);
                    }
                }
                assertThat(diffs).as("실제 hg 와 다른 해석").isEmpty();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void oddInputsNeverEscapeAsProgramErrors() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("nres2");
        try {
            Path dir = work.resolve("r");
            Files.createDirectories(dir);
            hg(dir, "init", ".");
            Files.writeString(dir.resolve("f"), "x\n");
            hg(dir, "commit", "-A", "-m", "c", "-u", "t", "-d", "0 0");
            try (Hg h = Hg.open(dir, options())) {
                for (String p : new String[] {"", " ", " tip", "tip ", "tip\n", "ti\u0000p", "\u0000", "\n", "\r\n", "\ud800", "\udfff", "x".repeat(100_000),
                        "-".repeat(100), "9".repeat(100), "0".repeat(41), "‮", "tip\u0000"}) {
                    String got = ours(h, p);
                    assertThat(got).as("[%s]", p.length() > 20 ? p.substring(0, 20) : p).isEqualTo("UNKNOWN");
                }
                // a null argument is a programming error (IllegalArgumentException, section 2)
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> h.resolve().setName(null).call())
                        .isInstanceOf(IllegalArgumentException.class);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
