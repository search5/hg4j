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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.model.Changeset;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.Vectors;

/**
 * S11 read hardening R3b2-24, 25, 26: input shapes accepted by history and info queries. Pins the current behavior at edges the
 * specification leaves open. Paths are repository paths, not patterns (D-3), so no pattern syntax is accepted. The exception is the path of
 * {@code log}: per H-7b it is normalized like hg does, dropping {@code .} segments, collapsing repeated {@code /} and stripping a trailing
 * {@code /} ({@code dir/}, {@code dir//a.txt}, {@code ./README}).
 */
class S11InputShapesTest {
    private static Hg open() throws Exception {
        Path repo = Vectors.bundle("S11", "repos.tar.xz").master().resolve("basic");
        return Hg.open(repo).includingSecret();
    }

    private static int count(Hg h, NodeId tip, long skip, Integer max, String path) throws Exception {
        LogCommand c = h.log().setStart(tip);
        if (skip != 0) {
            c.setSkip(skip);
        }
        if (max != null) {
            c.setMaxCount(max);
        }
        if (path != null) {
            c.setPath(path);
        }
        int n = 0;
        try (var cur = c.call()) {
            for (Changeset ignored : cur) {
                n++;
            }
        }
        return n;
    }

    @Test
    void logSkipAndLimit() throws Exception {
        try (Hg h = open()) {
            NodeId tip = h.tip().call();
            int all = count(h, tip, 0, null, null);
            assertThat(all).isEqualTo(8);
            assertThat(count(h, tip, 1, null, null)).isEqualTo(all - 1);
            assertThat(count(h, tip, all, null, null)).isZero();
            assertThat(count(h, tip, Long.MAX_VALUE, null, null)).isZero();
            assertThat(count(h, tip, 0, 3, null)).isEqualTo(3);
            assertThat(count(h, tip, 6, 5, null)).isEqualTo(2);
            assertThat(count(h, tip, 0, Integer.MAX_VALUE, null)).isEqualTo(all);
            // negative values are programming errors (IllegalArgumentException; section 2)
            assertThatThrownBy(() -> h.log().setStart(tip).setSkip(-1)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> h.log().setStart(tip).setMaxCount(-1)).isInstanceOf(IllegalArgumentException.class);
            // real hg 7.2 aborts both log --limit 0 and -1 with "limit must be positive", so zero is rejected too
            assertThatThrownBy(() -> h.log().setStart(tip).setMaxCount(0)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void logPathIsAFileOrAFolderExactlyAsGiven() throws Exception {
        try (Hg h = open()) {
            NodeId tip = h.tip().call();
            assertThat(count(h, tip, 0, null, "")).as("빈 경로는 거르지 않음").isEqualTo(8);
            assertThat(count(h, tip, 0, null, "README")).isEqualTo(2);
            assertThat(count(h, tip, 0, null, "dir")).as("폴더는 그 아래를 바꾼 이력").isEqualTo(4);
            assertThat(count(h, tip, 0, null, "bin")).isEqualTo(1);
            // paths absent from the repository, differing only in case, or padded with whitespace match nothing
            for (String p : new String[] {"nosuch", "REAdme", " README", "README ", "d", "\n"}) {
                assertThat(count(h, tip, 0, null, p)).as("[%s]", p).isZero();
            }
            // H-7b: '.' segments, repeated '/' and a trailing '/' are normalized like hg does
            assertThat(count(h, tip, 0, null, "README/")).isEqualTo(2);
            assertThat(count(h, tip, 0, null, "./README")).isEqualTo(2);
            assertThat(count(h, tip, 0, null, "dir/")).isEqualTo(4);
            assertThat(count(h, tip, 0, null, "dir/.")).isEqualTo(4);
            assertThat(count(h, tip, 0, null, "dir//a.txt")).isEqualTo(count(h, tip, 0, null, "dir/a.txt"));
            // shapes that can never be repository paths are errors (S16 P-5)
            for (String p : new String[] {"/", "/README", "../README", "dir/../README", "RE\u0000ADME"}) {
                assertThatThrownBy(() -> count(h, tip, 0, null, p)).as("[%s]", p.replace("\u0000", "\\0"))
                        .isInstanceOfSatisfying(HgLookupException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.UNKNOWN));
            }
        }
    }

    @Test
    void changesetsInfoListShapes() throws Exception {
        try (Hg h = open()) {
            NodeId tip = h.tip().call();
            NodeId n0 = h.resolve().setName("0").call();
            NodeId n1 = h.resolve().setName("1").call();
            assertThat(h.changesets().setNodes(List.of()).call()).isEmpty();
            assertThat(h.changesets().addNode(tip).addNode(tip).call()).hasSize(1);
            // results keep the input order
            assertThat(new ArrayList<>(h.changesets().setNodes(List.of(tip, n0, n1)).call().keySet())).containsExactly(tip, n0, n1);
            assertThat(new ArrayList<>(h.changesets().setNodes(List.of(n1, n0, tip)).call().keySet())).containsExactly(n1, n0, tip);
            // unknown nodes and the null node are omitted
            Map<NodeId, Changeset> r = h.changesets().addNode(NodeId.fromHex("1".repeat(40))).addNode(NodeId.fromHex("0".repeat(40))).addNode(tip).call();
            assertThat(r.keySet()).containsExactly(tip);
            // uppercase hex is accepted
            assertThat(h.changesets().addNode(NodeId.fromHex(tip.toHex().toUpperCase())).call()).hasSize(1);
            // tens of thousands of nodes are fine
            List<NodeId> many = new ArrayList<>();
            for (int i = 0; i < 50_000; i++) {
                many.add(i % 2 == 0 ? tip : n0);
            }
            assertThat(h.changesets().setNodes(many).call()).hasSize(2);
        }
    }

    @Test
    void pathArgumentsOfOtherQueries() throws Exception {
        try (Hg h = open()) {
            NodeId tip = h.tip().call();
            // entry lookup: a directory yields a folder, a trailing slash is tolerated and the empty path yields nothing (C-9)
            assertThat(h.manifest().setRevision(tip).setPath("dir").findOne()).isInstanceOf(io.github.search5.hg4j.model.PathEntry.Folder.class);
            assertThat(h.manifest().setRevision(tip).setPath("dir/").findOne()).isInstanceOf(io.github.search5.hg4j.model.PathEntry.Folder.class);
            assertThat(h.manifest().setRevision(tip).setPath("").findOne()).isNull();
            assertThat(h.manifest().setRevision(tip).setPath("nosuch").findOne()).isNull();
            // copy source: a missing path or a non-file is UNKNOWN, a file that was not copied yields null
            assertThat(h.copySource().setRevision(tip).setPath("README").call()).isNull();
            assertThatThrownBy(() -> h.copySource().setRevision(tip).setPath("dir").call()).isInstanceOf(HgLookupException.class);
            assertThatThrownBy(() -> h.copySource().setRevision(tip).setPath("nosuch").call()).isInstanceOf(HgLookupException.class);
        }
    }
}
