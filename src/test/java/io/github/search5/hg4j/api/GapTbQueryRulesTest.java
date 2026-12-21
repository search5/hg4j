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
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Test coverage gaps in query rules: S11 H-6 (ancestry test) and DF-5 (configuration does not affect diff). */
class GapTbQueryRulesTest {
    @TempDir
    Path repo;

    private String hg(String... args) throws Exception {
        TestHg.Out o = TestHg.run(repo, args);
        assertThat(o.rc()).as(String.join(" ", args) + ": " + o.out()).isZero();
        return o.out().trim();
    }

    private void commit(String file, String text) throws Exception {
        Files.writeString(repo.resolve(file), text);
        hg("commit", "-q", "-A", "-m", file, "-u", "t", "-d", "0 0");
    }

    private NodeId node(String rev) throws Exception {
        return NodeId.fromHex(hg("log", "-r", rev, "-T", "{node}"));
    }

    @Test
    void ancestryMatchesTheRevsetForEveryPair() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        hg("init", "-q", ".");
        commit("a", "a\n");
        commit("b", "b\n");
        hg("update", "-q", "0");
        commit("c", "c\n");
        hg("merge", "-q", "1");
        hg("commit", "-q", "-m", "m", "-u", "t", "-d", "0 0");
        hg("update", "-q", "null");
        commit("other", "o\n"); // a second root
        List<NodeId> all = new ArrayList<>();
        for (String r : new String[] {"null", "0", "1", "2", "3", "4"}) {
            all.add(node(r));
        }
        try (Hg h = Hg.open(repo)) {
            for (NodeId a : all) {
                for (NodeId b : all) {
                    boolean expected = !hg("log", "-r", a + " and ::" + b, "-T", "x").isEmpty();
                    assertThat(h.ancestry().setAncestor(a).setDescendant(b).call()).as(a + " " + b).isEqualTo(expected);
                }
            }
        }
    }

    private static byte[] diff(Path dir, NodeId from, NodeId to) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Hg h = Hg.open(dir)) {
            h.diff().setFrom(from).setTo(to).copyTo(out);
        }
        return out.toByteArray();
    }

    @Test
    void theDiffSectionOfHgrcDoesNotChangeTheResult() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        hg("init", "-q", ".");
        commit("f", "int main() {\n  a\n  b\n  c\n  d\n}\n");
        commit("f", "int main() {\n  a\n  b\n   c\n  d  \n\n}\n");
        NodeId from = node("0");
        NodeId to = node("1");
        byte[] plain = diff(repo, from, to);
        Files.writeString(repo.resolve(".hg/hgrc"), "[diff]\ngit = true\nnodates = true\nshowfunc = true\nignorews = true\n"
                + "ignoreblanklines = true\nignorewsamount = true\nunified = 0\nnoprefix = true\nword-diff = true\n");
        assertThat(diff(repo, from, to)).isEqualTo(plain);
        assertThat(plain).isNotEmpty();
    }
}
