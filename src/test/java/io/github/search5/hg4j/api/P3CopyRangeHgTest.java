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
import io.github.search5.hg4j.model.FileStatus;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * P3: checks against real hg, over every pair (ancestor relation, reverse direction, diverged pair, range containing a merge), the rule that the copy sources in the status of a range between two commits
 * are derived by following the copy records in the file history. The histories include repeated renames, a source deleted after a copy, merges, and a return to an old name.
 */
class P3CopyRangeHgTest {
    /** Setting the environment variable {@code P3_HG} to an hg executable compares with the Rust build. */
    private static final String HG = System.getenv().getOrDefault("P3_HG", "/usr/bin/hg");

    private static void sh(Path d, String... args) throws Exception {
        TestHg.Out o = TestHg.runWith(HG, d, args);
        assertThat(o.rc()).as(String.join(" ", args) + ": " + o.out()).isZero();
    }

    private static void put(Path d, String name, String text) throws Exception {
        Files.writeString(d.resolve(name), text, StandardCharsets.UTF_8);
    }

    private static String text(String tag) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 12; i++) {
            b.append("line ").append(i).append(' ').append(tag).append('\n');
        }
        return b.toString();
    }

    private static void commit(Path d, String msg) throws Exception {
        sh(d, "commit", "-A", "-m", msg, "-u", "t", "-d", "0 0");
    }

    /** Turns the lines of hg's {@code debugpathcopies} output ({@code SOURCE -> TARGET} lines) into a set of {@code TARGET <- SOURCE} entries. */
    private static TreeSet<String> parse(String out) {
        TreeSet<String> s = new TreeSet<>();
        for (String line : out.split("\n")) {
            if (!line.isEmpty()) {
                String[] p = line.split(" -> ");
                s.add(p[1] + " <- " + p[0]);
            }
        }
        return s;
    }

    @Test
    void rangeStatusCopiesEqualHgForEveryPair() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        Path root = SafeFiles.newTempDir("p3copy");
        try {
            Path d = root.resolve("r");
            Files.createDirectories(d);
            sh(d, "init");
            put(d, "a", text("a"));
            put(d, "b", text("b"));
            put(d, "c", text("c"));
            commit(d, "r0");
            sh(d, "mv", "a", "a2");
            commit(d, "r1 rename a");
            sh(d, "mv", "a2", "a3");
            put(d, "a3", text("a") + "more\n");
            commit(d, "r2 rename again and edit");
            sh(d, "cp", "b", "b2");
            sh(d, "rm", "b");
            commit(d, "r3 copy then delete source");
            sh(d, "cp", "c", "c2");
            put(d, "c", text("c") + "edit\n");
            commit(d, "r4 copy and edit source");
            sh(d, "up", "-q", "-r", "2");
            sh(d, "mv", "a3", "a3x");
            put(d, "d", text("d"));
            commit(d, "r5 branch rename");
            sh(d, "cp", "c", "cx");
            commit(d, "r6 branch copy");
            sh(d, "merge", "-q", "-r", "4");
            commit(d, "r7 merge");
            sh(d, "mv", "c2", "c3");
            put(d, "c3", text("c") + "c3\n");
            commit(d, "r8 rename copy");
            sh(d, "mv", "c3", "c4");
            commit(d, "r9 rename again");
            sh(d, "mv", "a3x", "a");
            commit(d, "r10 back to the old name");
            sh(d, "mv", "cx", "a3x");
            commit(d, "r11 other name reused");
            TestHg.Out lg = TestHg.runWith(HG, d, "log", "-T", "{node}\n");
            List<String> nodes = lg.out().lines().toList();
            assertThat(nodes).hasSize(12);
            List<String> failures = new ArrayList<>();
            int compared = 0;
            try (Hg h = Hg.open(d)) {
                for (String a : nodes) {
                    for (String b : nodes) {
                        if (a.equals(b)) {
                            continue;
                        }
                        TestHg.Out o = TestHg.runWith(HG, d, "debugpathcopies", a, b);
                        assertThat(o.rc()).as(o.out()).isZero();
                        TreeSet<String> want = parse(o.out());
                        TreeSet<String> got = new TreeSet<>();
                        try (var cur = h.status().setFrom(NodeId.fromHex(a)).setTo(NodeId.fromHex(b)).call()) {
                            for (FileStatus f : cur) {
                                if (f.copySource() != null) {
                                    got.add(f.path() + " <- " + f.copySource());
                                }
                            }
                        }
                        compared++;
                        if (!want.equals(got)) {
                            failures.add(a.substring(0, 8) + "->" + b.substring(0, 8) + " want " + want + " got " + got);
                        }
                    }
                }
            }
            assertThat(compared).isEqualTo(132);
            assertThat(failures).isEmpty();
        } finally {
            SafeFiles.deleteTree(root);
        }
    }
}
