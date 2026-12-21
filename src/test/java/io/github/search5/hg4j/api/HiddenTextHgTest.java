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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.HgRecording;
import vectors.SafeFiles;

/**
 * S10 B-67, B-67a, B-67b (SP-k): the error text for naming a hidden revision equals the text real hg 7.2 prints after {@code abort: }
 * (the first line and the hint line). It compares nine revision cases (pruned, one successor, split, chain, chain ending in a prune,
 * chain through a visible obsolete revision, unknown successor, divergence, pruned secret), five name forms (number, negative number, 12 characters,
 * 6-character prefix, 40 characters), 1-2 character prefixes (ambiguity), a global tag, a branch whose revisions are all hidden (unknown name) and a
 * bookmark (pin). The expected answers are replayed from a recording; re-record with HG4J_HG_LIVE=1.
 */
@Tag("serial")
class HiddenTextHgTest {
    private static final String HG = "/usr/bin/hg";
    private static final String NOISE = "\"obsolete\" feature not enabled";

    private static String hg(Path dir, String... args) throws Exception {
        String[] full = new String[args.length + 2];
        full[0] = "--config";
        full[1] = "experimental.evolution.createmarkers=true";
        System.arraycopy(args, 0, full, 2, args.length);
        TestHg.Out o = TestHg.run(dir, full);
        assertThat(o.rc()).as(String.join(" ", args) + ": " + o.out()).isZero();
        return o.out().trim();
    }

    private static void commit(Path dir, int i, String... extra) throws Exception {
        Files.writeString(dir.resolve("f" + i), i + "\n");
        hg(dir, "commit", "-A", "-m", "c" + i, "-u", "t", "-d", "0 0");
    }

    /** Marker timestamps must also be fixed for the recorded repository to be deterministic; each marker gets an increasing timestamp in creation order (this class is serial). */
    private static int markerClock;

    private static void obsolete(Path dir, String... nodes) throws Exception {
        List<String> args = new java.util.ArrayList<>(List.of("debugobsolete", "-d", ++markerClock + " 0"));
        args.addAll(List.of(nodes));
        hg(dir, args.toArray(String[]::new));
    }

    private static String node(Path dir, int rev) throws Exception {
        return hg(dir, "--hidden", "log", "-r", Integer.toString(rev), "-T", "{node}");
    }

    /**
     * Scene description used as the recording key, so changing its text invalidates the recording. The repository that {@code build} actually creates has revisions 0-40
     * and a single bookmark, {@code bk} (revision 14). The "27 bookmark bk2" in the description does not exist in this repository, and revisions 28-40 come from the
     * prune and successor markers at the end of {@code build} (divergence, subset, pruned successor, chain through a diverged successor).
     */
    private static final String SCRIPT = String.join("\n",
            "0 base; 1..: 각각 0 의 자식(별도 head)",
            "1 prune; 2->3; 4->6,5(split, marker 순서); 7->8, 8 prune; 10->11->12; 13->14->15 with bookmark bk on 14",
            "16->모르는 node; 17->18 then 17->19; 20->22 then 20->21; 21 22 ... secret 23 pruned; 24 전역 tag gt 대상 prune; 26 branch hb prune; 27 bookmark bk2",
            "probes: 번호, 음수, 12자, 6자, 40자, 1~2자 접두, gt, hb, bk, tip",
            "marker 시각: 만든 순서대로 1, 2, ... 초");

    /** Builds the repository (numbered revisions 0-40, including one tag revision). All timestamps are fixed so the nodes are deterministic. */
    private static void build(Path dir) throws Exception {
        markerClock = 0;
        hg(dir, "init", ".");
        commit(dir, 0);
        for (int i = 1; i <= 23; i++) {
            hg(dir, "update", "-q", "-r", "0");
            commit(dir, i);
        }
        hg(dir, "update", "-q", "-r", "0");
        commit(dir, 24); // revision 24
        hg(dir, "update", "-q", "-r", "0");
        hg(dir, "tag", "-f", "-r", "24", "gt", "-u", "t", "-d", "0 0"); // revision 25: the tag revision (a child of 0)
        hg(dir, "update", "-q", "-r", "0");
        hg(dir, "branch", "-q", "hb");
        commit(dir, 26);
        hg(dir, "update", "-q", "-r", "0");
        commit(dir, 27);
        for (int i = 28; i <= 40; i++) {
            hg(dir, "update", "-q", "-r", "0");
            commit(dir, i);
        }
        hg(dir, "update", "-q", "-r", "0");
        hg(dir, "bookmark", "-r", "14", "bk");
        hg(dir, "phase", "--secret", "--force", "-r", "23");
        String[] n = new String[41];
        for (int i = 0; i < 41; i++) {
            n[i] = node(dir, i);
        }
        obsolete(dir, n[1]);
        obsolete(dir, n[2], n[3]);
        obsolete(dir, n[4], n[6], n[5]);
        obsolete(dir, n[7], n[8]);
        obsolete(dir, n[8]);
        obsolete(dir, n[10], n[11]);
        obsolete(dir, n[11], n[12]);
        obsolete(dir, n[13], n[14]);
        obsolete(dir, n[14], n[15]);
        obsolete(dir, n[16], "1".repeat(40));
        obsolete(dir, n[17], n[18]);
        obsolete(dir, n[17], n[19]);
        obsolete(dir, n[20], n[22]);
        obsolete(dir, n[20], n[21]);
        obsolete(dir, n[23]);
        obsolete(dir, n[24]);
        obsolete(dir, n[26]);
        obsolete(dir, n[27]);
        // divergence (two or more different sets), a subset that is one split, a split whose one successor is pruned, and a chain through a diverged successor
        obsolete(dir, n[28], n[29]);
        obsolete(dir, n[28], n[30]);
        obsolete(dir, n[31], n[32], n[33]);
        obsolete(dir, n[31], n[32]);
        obsolete(dir, n[36]);
        obsolete(dir, n[34], n[35], n[36]);
        obsolete(dir, n[37], n[38]);
        obsolete(dir, n[38], n[39]);
        obsolete(dir, n[38], n[40]);
    }

    private static List<String> probes(Path dir, int count) throws Exception {
        Set<String> out = new LinkedHashSet<>();
        for (int r = 0; r < count; r++) {
            String nd = node(dir, r);
            out.add(Integer.toString(r));
            out.add(Integer.toString(r - count));
            out.add(nd.substring(0, 12));
            out.add(nd.substring(0, 6));
            out.add(nd);
            out.add(nd.substring(0, 1));
            out.add(nd.substring(0, 2));
        }
        out.removeIf(p -> p.matches("(?i)f{1,40}"));
        out.addAll(List.of("gt", "hb", "bk", "tip", "nosuchname", "99", "-99"));
        return new ArrayList<>(out);
    }

    private static String normalize(TestHg.Out o) {
        List<String> lines = new ArrayList<>();
        for (String l : o.out().split("\n")) {
            if (!l.isBlank() && !l.contains(NOISE)) {
                lines.add(l);
            }
        }
        if (o.rc() == 0) {
            return "OK " + lines.get(0).trim();
        }
        String first = lines.get(0);
        lines.set(0, first.startsWith("abort: ") ? first.substring(7) : first);
        return String.join("\n", lines);
    }

    private static Map<String, Object> live() throws Exception {
        Path work = SafeFiles.newTempDir("hiddentext");
        try {
            Path dir = work.resolve("r");
            Files.createDirectories(dir);
            build(dir);
            int count = Integer.parseInt(hg(dir, "--hidden", "log", "-r", "tip", "-T", "{rev}")) + 1;
            Map<String, Object> answers = new LinkedHashMap<>();
            for (String p : probes(dir, count)) {
                // pass the name as --rev= so a name starting with `-` is not read as an option; --hidden is not given
                answers.put(p, normalize(TestHg.run(dir, "log", "--rev=" + p, "-T", "{node}")));
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("repo", HgRecording.snapshotRepo(dir));
            data.put("count", (long) count);
            data.put("answers", answers);
            return data;
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** Restoring the repository of the recording (the standard build) and asking the same names of the Rust build 7.2.4 yields the same text. */
    @SuppressWarnings("unchecked")
    @Test
    void rust_판_hg_도_녹화와_같은_글을_낸다() throws Exception {
        HgRecording rec = HgRecording.open("gapg-hidden-text", HG);
        assumeTrue(TestHg.rustAvailable() && (rec.hgAvailable() || rec.hasRecordings()), "Rust 판 hg 가 없음");
        Map<String, Object> data = rec.obtain("hidden-text", SCRIPT + "\n" + HiddenTextHgTest.class.getName() + "build-v2", HiddenTextHgTest::live);
        Map<String, Object> answers = (Map<String, Object>) data.get("answers");
        Path work = SafeFiles.newTempDir("hiddentext-rust");
        List<String> diffs = new ArrayList<>();
        try {
            Path dir = work.resolve("r");
            Files.createDirectories(dir);
            HgRecording.restoreRepo((Map<String, Object>) data.get("repo"), dir);
            for (Map.Entry<String, Object> e : answers.entrySet()) {
                String got = normalize(TestHg.runWith(TestHg.RUST, dir, "log", "--rev=" + e.getKey(), "-T", "{node}"));
                if (!got.equals(e.getValue())) {
                    diffs.add("[" + e.getKey() + "] 표준: " + e.getValue() + " Rust: " + got);
                }
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
        assertThat(answers).hasSizeGreaterThan(50);
        assertThat(diffs).as("Rust 판과 다른 글").isEmpty();
    }

    @SuppressWarnings("unchecked")
    @Test
    void 모든_이름_형식과_경우에서_hg_와_같은_글을_낸다() throws Exception {
        HgRecording rec = HgRecording.open("gapg-hidden-text", HG);
        assumeTrue(rec.hgAvailable() || rec.hasRecordings(), "hg 도 녹화도 없음");
        Map<String, Object> data = rec.obtain("hidden-text", SCRIPT + "\n" + HiddenTextHgTest.class.getName() + "build-v2", HiddenTextHgTest::live);
        Map<String, Object> answers = (Map<String, Object>) data.get("answers");
        Path work = SafeFiles.newTempDir("hiddentext-ours");
        List<String> diffs = new ArrayList<>();
        int hidden = 0;
        try {
            Path dir = work.resolve("r");
            Files.createDirectories(dir);
            HgRecording.restoreRepo((Map<String, Object>) data.get("repo"), dir);
            OpenOptions opts = OpenOptions.defaults().environment(HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
            try (Hg h = Hg.open(dir, opts).includingSecret()) {
                for (Map.Entry<String, Object> e : answers.entrySet()) {
                    String want = (String) e.getValue();
                    String got;
                    try {
                        got = "OK " + h.resolve().setName(e.getKey()).call().toHex();
                    } catch (HgException x) {
                        got = x.getMessage();
                        if (x.kind() == HgErrorKind.HIDDEN) {
                            hidden++;
                        }
                    }
                    if (!want.equals(got)) {
                        diffs.add("[" + e.getKey() + "]\n  hg: " + want.replace("\n", "\\n") + "\n  우리: " + got.replace("\n", "\\n"));
                    }
                }
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
        rec.flush(false);
        assertThat(hidden).as("hidden 오류가 실제로 여러 번 나왔는가").isGreaterThan(50);
        assertThat(answers.values()).anyMatch(v -> ((String) v).contains("was split as: "));
        assertThat(answers.values()).anyMatch(v -> ((String) v).contains("was rewritten as: "));
        assertThat(answers.values()).anyMatch(v -> ((String) v).contains("is pruned"));
        assertThat(answers.values()).anyMatch(v -> ((String) v).contains("has diverged")); // for divergence hg does not pick one set; it prints this text (absent from the B-67a table in the specification)
        assertThat(diffs).as("hg 와 다른 글").isEmpty();
        assertThat(rec.mismatches()).isEmpty();
    }

    // ------------------------------------------------------------------ wire(S05 W-14h, S10 B-67c)

    private static final String WIRE_SCRIPT = "wire: lookup 번호, 음수, 12자, 6자, 40자, 1~2자 접두, gt, hb, bk, tip; known 모든 node (개정 23 secret 제외); build-v2";

    private static String frame(String cmd, String... kv) {
        StringBuilder sb = new StringBuilder(cmd + "\n");
        for (int i = 0; i < kv.length; i += 2) {
            sb.append(kv[i]).append(' ').append(kv[i + 1].length()).append('\n').append(kv[i + 1]);
        }
        return sb.toString();
    }

    /** Keys that match revision 23 (secret) are left out: a secret revision in the default scope is an intentional difference from hg (S05 W-14b to W-14f). */
    private static Map<String, String> wireInputs(Path dir, int count) throws Exception {
        String secret = node(dir, 23);
        Map<String, String> in = new LinkedHashMap<>();
        for (String p : probes(dir, count)) {
            if (p.equals("23") || p.equals(Integer.toString(23 - count)) || secret.startsWith(p) || p.equals("99") || p.equals("-99")) {
                continue;
            }
            in.put("lookup[" + p + "]", frame("lookup", "key", p) + "heads\n");
        }
        StringBuilder nodes = new StringBuilder();
        for (int r = 0; r < count; r++) {
            if (r != 23) {
                nodes.append(nodes.length() == 0 ? "" : " ").append(node(dir, r));
            }
        }
        in.put("known[all]", frame("known", "nodes", nodes.toString()) + "heads\n");
        return in;
    }

    private static Map<String, Object> liveWire() throws Exception {
        Path work = SafeFiles.newTempDir("hiddentext-wire");
        try {
            Path dir = work.resolve("r");
            Files.createDirectories(dir);
            build(dir);
            int count = Integer.parseInt(hg(dir, "--hidden", "log", "-r", "tip", "-T", "{rev}")) + 1;
            Map<String, Object> answers = new LinkedHashMap<>();
            for (Map.Entry<String, String> e : wireInputs(dir, count).entrySet()) {
                List<String> cmd = new ArrayList<>(List.of("bash", "-c", "ulimit -v 4000000; exec \"$0\" -R \"$1\" serve --stdio", HG, dir.toString()));
                ProcessBuilder pb = new ProcessBuilder(cmd);
                pb.environment().put("HGRCPATH", "/dev/null");
                pb.environment().put("HGPLAIN", "1");
                pb.environment().put("LC_ALL", "C");
                pb.redirectError(ProcessBuilder.Redirect.DISCARD);
                Process p = pb.start();
                p.getOutputStream().write(e.getValue().getBytes(StandardCharsets.ISO_8859_1));
                p.getOutputStream().close();
                byte[] o = p.getInputStream().readAllBytes();
                p.waitFor(60, java.util.concurrent.TimeUnit.SECONDS);
                answers.put(e.getKey(), new String(o, StandardCharsets.ISO_8859_1));
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("repo", HgRecording.snapshotRepo(dir));
            data.put("count", (long) count);
            data.put("inputs", new LinkedHashMap<String, Object>(wireInputs(dir, count)));
            data.put("answers", answers);
            return data;
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    void wire_lookup_과_known_이_hg_와_같다() throws Exception {
        HgRecording rec = HgRecording.open("gapg-hidden-text", HG);
        assumeTrue(rec.hgAvailable() || rec.hasRecordings(), "hg 도 녹화도 없음");
        Map<String, Object> data = rec.obtain("hidden-wire", WIRE_SCRIPT, HiddenTextHgTest::liveWire);
        Map<String, Object> answers = (Map<String, Object>) data.get("answers");
        Map<String, Object> inputs = (Map<String, Object>) data.get("inputs");
        Path work = SafeFiles.newTempDir("hiddentext-wire-ours");
        List<String> diffs = new ArrayList<>();
        try {
            Path dir = work.resolve("r");
            Files.createDirectories(dir);
            HgRecording.restoreRepo((Map<String, Object>) data.get("repo"), dir);
            try (Hg h = Hg.open(dir, OpenOptions.defaults())) {
                HgSshServer server = HgSshServer.builder(h, HgServerPolicy.defaults()).build();
                for (Map.Entry<String, Object> e : answers.entrySet()) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    server.handle(new ByteArrayInputStream(((String) inputs.get(e.getKey())).getBytes(StandardCharsets.ISO_8859_1)), out,
                            new ByteArrayOutputStream(), false);
                    String got = new String(out.toByteArray(), StandardCharsets.ISO_8859_1);
                    if (!got.equals(e.getValue())) {
                        diffs.add(e.getKey() + "\n  hg: " + ((String) e.getValue()).replace("\n", "\\n") + "\n  우리: " + got.replace("\n", "\\n"));
                    }
                }
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
        rec.flush(false);
        // S10 B-27: the filtered revision text answering a request for a hidden revision
        assertThat(answers.values()).anyMatch(v -> ((String) v).contains("filtered revision '"));
        assertThat(answers.values()).anyMatch(v -> ((String) v).contains("0 unknown revision 'gt'"));
        assertThat(answers.values()).anyMatch(v -> ((String) v).contains("00changelog@"));
        assertThat(diffs).as("hg 와 다른 wire 답").isEmpty();
        assertThat(rec.mismatches()).isEmpty();
    }

    /**
     * B-67e: when the successor revision is secret, the default scope does not print its 12-character id (an intentional difference from hg); the "include secret" scope matches hg.
     * Real hg must be available because the repository is built with it.
     */
    @Test
    void secret_대체는_기본_범위에서_싣지_않고_포함_범위에서는_hg_와_같다() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("hiddentext-secret");
        try {
            Path dir = work.resolve("r");
            Files.createDirectories(dir);
            hg(dir, "init", ".");
            commit(dir, 0);
            for (int i = 1; i <= 5; i++) {
                hg(dir, "update", "-q", "-r", "0");
                commit(dir, i);
            }
            hg(dir, "phase", "--secret", "--force", "-r", "2");
            hg(dir, "phase", "--secret", "--force", "-r", "5");
            String n1 = node(dir, 1);
            String n2 = node(dir, 2);
            String n3 = node(dir, 3);
            String n4 = node(dir, 4);
            String n5 = node(dir, 5);
            obsolete(dir, n1, n2); // 1 -> 2(secret)
            obsolete(dir, n3, n4, n5); // 3 is split into 4 (visible) and 5 (secret)
            String hg1 = normalize(TestHg.run(dir, "log", "--rev=1", "-T", "{node}"));
            String hg3 = normalize(TestHg.run(dir, "log", "--rev=3", "-T", "{node}"));
            assertThat(hg1).as("hg 는 secret 대체의 12자를 적는다").contains("was rewritten as: " + n2.substring(0, 12));
            assertThat(hg3).contains("was split as: " + n4.substring(0, 12) + ", " + n5.substring(0, 12));
            OpenOptions opts = OpenOptions.defaults().environment(HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
            try (Hg h = Hg.open(dir, opts)) {
                assertThat(messageOf(h, "1")).isEqualTo("hidden revision '1' is pruned\n(use --hidden to access hidden revisions)");
                assertThat(messageOf(h, "3")).isEqualTo("hidden revision '3' was rewritten as: " + n4.substring(0, 12)
                        + "\n(use --hidden to access hidden revisions)");
                // the 12-character id of the secret successor appears nowhere
                assertThat(messageOf(h, "1") + messageOf(h, "3")).doesNotContain(n2.substring(0, 12)).doesNotContain(n5.substring(0, 12));
                // naming a visible secret revision by number leaks neither its phase nor its successors
                assertThat(messageOf(h, "2")).isEqualTo("hidden revision '2' is pruned\n(use --hidden to access hidden revisions)");
            }
            try (Hg h = Hg.open(dir, opts).includingSecret()) {
                assertThat(messageOf(h, "1")).isEqualTo(hg1);
                assertThat(messageOf(h, "3")).isEqualTo(hg3);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static String messageOf(Hg h, String name) {
        try {
            return "OK " + h.resolve().setName(name).call().toHex();
        } catch (HgException e) {
            return e.getMessage();
        }
    }
}
