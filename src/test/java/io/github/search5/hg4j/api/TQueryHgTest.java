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
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.internal.TestHg;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** Query tests compared against real hg. */
class TQueryHgTest {
    private Path root;

    @BeforeEach
    void setUp() throws IOException {
        assumeThat(TestHg.available()).isTrue();
        root = SafeFiles.newTempDir("tqhg");
    }

    @AfterEach
    void tearDown() throws IOException {
        if (root != null) {
            SafeFiles.deleteTree(root);
        }
    }

    private static String hg(Path d, String... args) throws Exception {
        List<String> a = new ArrayList<>(List.of("--config", "experimental.evolution=all"));
        a.addAll(List.of(args));
        TestHg.Out o = TestHg.run(d, a.toArray(String[]::new));
        assertThat(o.rc()).as(String.join(" ", args) + ": " + o.out()).isZero();
        return o.out();
    }

    private Path init(String name) throws Exception {
        Path d = Files.createDirectories(root.resolve(name));
        hg(d, "init");
        return d;
    }

    private static void commit(Path d, String file, String text, String msg) throws Exception {
        Files.writeString(d.resolve(file), text);
        hg(d, "commit", "-A", "-m", msg, "-d", "0 0");
    }

    private static NodeId node(Path d, String rev) throws Exception {
        return NodeId.fromHex(hg(d, "log", "--hidden", "-r", rev, "-T", "{node}").trim());
    }

    /** While a download is in progress, even if another process (hg) commits and pushes, an already opened stream keeps its original content. */
    @Test
    void anOpenStreamKeepsItsContentWhileAnotherProcessWritesAndPushes() throws Exception {
        Path d = init("r");
        String big = "line of the big file\n".repeat(300_000);
        commit(d, "big", big, "one");
        Path other = root.resolve("other");
        hg(root, "clone", "-q", d.toString(), other.toString());
        commit(other, "pushed", "p\n", "from other");
        try (Hg h = Hg.open(d)) {
            NodeId first = h.tip().call();
            try (InputStream in = h.cat().setRevision(first).setPath("big").openStream()) {
                byte[] head = in.readNBytes(1000);
                hg(other, "push", "-q", "-f", d.toString());
                commit(d, "big", "replaced\n", "two");
                byte[] rest = in.readAllBytes();
                assertThat(new String(head, StandardCharsets.UTF_8) + new String(rest, StandardCharsets.UTF_8)).isEqualTo(big);
            }
            try (Hg fresh = Hg.open(d)) {
                assertThat(fresh.tip().call()).as("새 핸들").isEqualTo(node(d, "tip"));
            }
            assertThat(h.tip().call()).as("먼저 연 핸들은 읽기 시점을 유지한다").isEqualTo(first);
        }
    }

    /** The annotate origin for a history with several layers of obsolete markers (repeated amend) matches hg. */
    @Test
    void annotateAfterRepeatedAmendsNamesTheSameOriginsAsHg() throws Exception {
        Path d = init("r");
        commit(d, "f", "a\nb\n", "base");
        commit(d, "f", "a\nb\nc\n", "add c");
        for (int i = 0; i < 3; i++) {
            Files.writeString(d.resolve("f"), "a\nb\nc\n" + "x\n".repeat(i + 1));
            hg(d, "commit", "--amend", "-m", "amend " + i, "-d", "0 0");
        }
        commit(d, "f", "a\nB\nc\nx\nx\nx\n", "edit b");
        List<String> want = hg(d, "annotate", "-c", "--debug", "-r", "tip", "f").lines().map(l -> l.substring(0, 40)).toList();
        try (Hg h = Hg.open(d)) {
            var a = h.annotate().setRevision(h.tip().call()).setPath("f").call();
            assertThat(a.lines().stream().map(l -> l.origin().node().toHex()).toList()).isEqualTo(want);
        }
    }

    /** In a criss-cross history across different repositories (fork), the status and diff bodies match hg. */
    @Test
    void crissCrossStatusAndDiffAcrossAForkEqualHg() throws Exception {
        Path d = init("r");
        commit(d, "a", "1\n2\n3\n4\n5\n", "base");
        hg(d, "mv", "a", "b");
        hg(d, "commit", "-m", "rename", "-d", "0 0");
        hg(d, "up", "-q", "-r", "0");
        commit(d, "c", "c\n", "other");
        hg(d, "up", "-q", "-r", "1");
        hg(d, "merge", "-q", "-r", "2");
        hg(d, "commit", "-m", "m1", "-d", "0 0");
        hg(d, "up", "-q", "-r", "2");
        hg(d, "merge", "-q", "-r", "1");
        hg(d, "commit", "-m", "m2", "-d", "1 0");
        commit(d, "b", "1\n2\n3\n4\n5\n6\n", "on m2");
        Path fork = root.resolve("fork");
        hg(root, "clone", "-q", d.toString(), fork.toString());
        hg(fork, "up", "-q", "-r", "3");
        commit(fork, "e", "e\n", "fork only");
        // hg's answer is obtained by gathering both histories into one repository
        Path both = root.resolve("both");
        hg(root, "clone", "-q", d.toString(), both.toString());
        hg(both, "pull", "-q", "-f", fork.toString());
        NodeId from = node(d, "tip");
        NodeId to = node(fork, "tip");
        TreeSet<String> want = new TreeSet<>(hg(both, "status", "-C", "--rev", from.toHex(), "--rev", to.toHex()).lines().toList());
        try (Hg h = Hg.open(d); Hg other = Hg.open(fork)) {
            TreeSet<String> got = new TreeSet<>();
            try (var c = h.status().setFrom(from).setTo(to).setOtherRepository(other).call()) {
                for (var f : c) {
                    got.add(f.status().name().charAt(0) + " " + f.path());
                    if (f.copySource() != null) {
                        got.add("  " + f.copySource());
                    }
                }
            }
            assertThat(got).isEqualTo(want);
            java.io.ByteArrayOutputStream patch = new java.io.ByteArrayOutputStream();
            h.diff().setFrom(from).setTo(to).setOtherRepository(other).setOptions(io.github.search5.hg4j.query.DiffOptions.builder().git(true).build()).copyTo(patch);
            assertThat(patch.toString(java.nio.charset.StandardCharsets.UTF_8).strip())
                    .isEqualTo(hg(both, "diff", "--git", "--rev", from.toHex(), "--rev", to.toHex()).strip());
        }
    }
}
