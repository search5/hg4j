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
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Read-rule candidate R3-23 (S08 section 6, high risk), the remaining part: when the remote answer has the wrong shape. The batch answers of {@code heads} and {@code known}
 * were covered by {@code S08ResponseShapesTest}; this test alters the answer to {@code lookup}, which {@code pull -r} sends as the first batch
 * (key {@code batch:lookup} of {@link TamperProxy}). The same tampering is given to a real hg 7.2 client and to this library, and the outcome, the received revisions
 * and the verify result are compared. Observation: a real hg client sends over batch even when {@code batch} is removed from the advertisement (in both versions), so the per-command
 * paths that are not batch ({@code heads}, {@code known}, {@code listkeys phases} alone) cannot be observed with real hg. The places where this library is stricter than hg are listed in
 * {@link #STRICTER}.
 */
class RemoteAnswerShapesHgTest {
    private static Path work;
    private static Path src;
    private static String tip;
    private static String rev1;

    @BeforeAll
    static void build() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        work = SafeFiles.newTempDir("s08answers-");
        src = work.resolve("src");
        assertThat(TestHg.run(work, "init", src.toString()).rc()).isZero();
        for (int i = 1; i <= 4; i++) {
            Files.writeString(src.resolve("f" + i), "x" + i + "\n");
            assertThat(TestHg.run(src, "add", "f" + i).rc()).isZero();
            assertThat(TestHg.run(src, "commit", "-m", "c" + i).rc()).isZero();
        }
        tip = TestHg.run(src, "log", "-r", "tip", "-T", "{node}").out().trim();
        rev1 = TestHg.run(src, "log", "-r", "1", "-T", "{node}").out().trim();
    }

    @AfterAll
    static void clean() throws Exception {
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    private record Obs(boolean ok, String revs, int verifyRc) {}

    private static Path partialClone(String name) throws Exception {
        Path dst = work.resolve("dst-" + name);
        assertThat(TestHg.run(work, "clone", "-q", "-r", "1", src.toString(), dst.toString()).rc()).isZero();
        return dst;
    }

    private static Obs observe(Path dst, boolean ok) throws Exception {
        String revs = TestHg.run(dst, "log", "-T", "{rev} ").out().trim();
        return new Obs(ok, revs, TestHg.run(work, "-R", dst.toString(), "verify", "-q").rc());
    }

    private static Obs hgClient(String name, int port, String rev) throws Exception {
        Path dst = partialClone("h-" + name);
        List<String> a = new java.util.ArrayList<>(List.of("-R", dst.toString(), "pull", "-q"));
        if (rev != null) {
            a.addAll(List.of("-r", rev));
        }
        a.add("http://127.0.0.1:" + port + "/");
        int rc = TestHg.run(work, a.toArray(String[]::new)).rc();
        return observe(dst, rc == 0);
    }

    private static Obs ours(String name, int port, String rev) throws Exception {
        Path dst = partialClone("o-" + name);
        HgEnvironment env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
        boolean ok = true;
        try (Hg h = Hg.open(dst, OpenOptions.defaults().environment(env))) {
            PullCommand c = h.pull().setSource("http://127.0.0.1:" + port + "/");
            if (rev != null) {
                c.setRevisions(List.of(rev));
            }
            c.call();
        } catch (Throwable t) {
            ok = false;
        }
        return observe(dst, ok);
    }

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    private record Case(Map<String, byte[]> replace, String rev) {}

    private static Map<String, Case> cases() {
        Map<String, Case> m = new LinkedHashMap<>();
        String[] lookups = {"0 " + tip + "\n", "1 " + tip + "\n", "0 zzzz\n", "0 \n", "", "1 error\n", "0 " + tip.toUpperCase(java.util.Locale.ROOT) + "\n",
                "0 " + tip.substring(0, 39) + "\n", "0 " + tip, "1 " + tip, "0 " + "e".repeat(40) + "\n", "0 " + tip + "\n0 " + rev1 + "\n",
                "0 " + tip + " x\n", "0  " + tip + "\n", "2 " + tip + "\n", "0 " + rev1 + "\n", "garbage", "0\n", "0 " + "0".repeat(40) + "\n",
                "1 " + tip.substring(0, 38) + "\n", "1  " + tip + "\n", " 1 " + tip + "\n", "+1 " + tip + "\n", "01 " + tip + "\n", "1_0 " + tip + "\n",
                "-1 " + tip + "\n", "1\t" + tip + "\n", "1 " + tip + "\r\n", "1 " + tip + "\n\n", "1 " + tip + "x", "1 " + tip + " \n", "1 " + tip + "\nx",
                // R-40a: reads as a success but the node is unknown to the remote
                "1 " + "e".repeat(40) + "\n"};
        int i = 0;
        for (String l : lookups) {
            // results of the batch: listkeys bookmarks (empty value); lookup
            m.put("lookup-" + (i++), new Case(Map.of("batch:lookup", b(";" + l)), "3"));
        }
        return m;
    }

    /** The shapes where this library deliberately is stricter than, or differs from, hg, with the reasons. */
    private static final Map<String, String> STRICTER = Map.of(
            "lookup-14", "R-40a(2026-12-08): 성공 칸은 1 만", "lookup-22", "+1", "lookup-23", "01", "lookup-24", "1_0", "lookup-25", "-1",
            "lookup-29", "끝은 개행 하나여야 함");

    @Test
    void commandAnswersOfOddShapeAreHandledLikeRealHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        StringBuilder diffs = new StringBuilder();
        for (Map.Entry<String, Case> e : cases().entrySet()) {
            try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(work, src, List.of());
                    TamperProxy proxy = new TamperProxy(serve.port, Set.of(), e.getValue().replace(), "", 0)) {
                Obs h = hgClient(e.getKey(), proxy.port, e.getValue().rev());
                Obs o = ours(e.getKey(), proxy.port, e.getValue().rev());
                if (STRICTER.containsKey(e.getKey())) {
                    assertThat(o.toString()).as(e.getKey()).contains("ok=false");
                } else if (!h.equals(o)) {
                    diffs.append(e.getKey()).append(" hg=").append(h).append(" ours=").append(o).append('\n');
                }
            }
        }
        assertThat(diffs.toString()).isEmpty();
    }
}
