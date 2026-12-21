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

import static io.github.search5.hg4j.api.S18Support.B;
import static io.github.search5.hg4j.api.S18Support.S;
import static io.github.search5.hg4j.api.S18Support.V;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.BranchName;
import io.github.search5.hg4j.HgScope;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RevisionSelector.Rev;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.model.BookmarkInfo;
import io.github.search5.hg4j.model.BranchHead;
import io.github.search5.hg4j.model.Changeset;
import io.github.search5.hg4j.model.FileStatus;
import io.github.search5.hg4j.model.ManifestEntry;
import io.github.search5.hg4j.model.TagInfo;
import io.github.search5.hg4j.query.TagVisibility;
import io.github.search5.hg4j.query.ArchiveFormat;
import io.github.search5.hg4j.HgCursor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** S18 U3: read commands that follow the handle scope (RT-16 to RT-25, part of RT-61, RT-62, RT-68, RT-71). */
class S18ReadCommandsTest {
    private static Path root;

    @BeforeAll
    static void setUp() throws Exception {
        root = S18Support.copy("r", "r3", "r4", "r6", "r7", "e1", "e3");
    }

    @AfterAll
    static void tearDown() throws Exception {
        S18Support.delete(root);
    }

    private static Hg hg(String repo, HgScope scope) throws Exception {
        return S18Support.open(root, repo, scope);
    }

    private static <T> List<T> list(HgCursor<T> c) throws Exception {
        List<T> out = new ArrayList<>();
        try (c) {
            for (T t : c) {
                out.add(t);
            }
        }
        return out;
    }

    private static List<Integer> revsOf(Hg h, List<Changeset> cs) throws Exception {
        List<Integer> out = new ArrayList<>();
        for (Changeset c : cs) {
            for (int r = 0; r < 64; r++) {
                if (S18Support.node(h, r).equals(c.node())) {
                    out.add(r);
                    break;
                }
            }
        }
        return out;
    }

    private static void assertHidden(org.junit.jupiter.api.function.Executable e) {
        assertThatThrownBy(e::execute).isInstanceOfSatisfying(HgLookupException.class,
                x -> assertThat(x.kind()).isEqualTo(HgErrorKind.HIDDEN));
    }

    @Test
    void rt16Log() throws Exception {
        try (Hg all = hg("r", B)) {
            NodeId n2 = S18Support.node(all, 2);
            NodeId n3 = S18Support.node(all, 3);
            NodeId n27 = S18Support.node(all, 27);
            assertThat(revsOf(all, list(all.log().setStart(n2).call()))).containsExactly(2, 1, 0);
            assertThat(revsOf(all, list(all.log().setStart(n2).setPath("c").call()))).containsExactly(2);
            for (HgScope sc : S18Support.ALL) {
                try (Hg h = hg("r", sc)) {
                    assertThat(revsOf(all, list(h.log().setStart(n27).call()))).containsExactly(27, 1, 0);
                    assertThat(revsOf(all, list(h.log().setStart(n3).setPath("c").call()))).containsExactly(3);
                }
            }
            for (HgScope sc : new HgScope[] {V, S}) {
                try (Hg h = hg("r", sc)) {
                    assertHidden(() -> list(h.log().setStart(n2).call()));
                }
            }
        }
        try (Hg all = hg("r6", B)) {
            NodeId n24 = S18Support.node(all, 24);
            assertThat(revsOf(all, list(all.log().setStart(n24).call()))).containsExactly(24, 23, 3, 1, 0);
            for (HgScope sc : new HgScope[] {V, S}) {
                try (Hg h = hg("r6", sc)) {
                    assertHidden(() -> list(h.log().setStart(n24).call()));
                }
            }
        }
    }

    @Test
    void rt17RangeAndAncestry() throws Exception {
        try (Hg all = hg("r", B)) {
            NodeId n1 = S18Support.node(all, 1);
            NodeId n2 = S18Support.node(all, 2);
            NodeId n3 = S18Support.node(all, 3);
            assertThat(revsOf(all, list(all.range().setInclude(n3).setExclude(n2).call()))).containsExactly(3);
            assertThat(all.ancestry().setAncestor(n2).setDescendant(n3).call()).isFalse();
            assertThat(all.ancestry().setAncestor(n2).setDescendant(n2).call()).isTrue();
            assertThat(all.ancestry().setAncestor(n1).setDescendant(n2).call()).isTrue();
            try (Hg s = hg("r", S)) {
                assertHidden(() -> s.ancestry().setAncestor(n1).setDescendant(n2).call());
            }
        }
    }

    @Test
    void rt18ReadHiddenContent() throws Exception {
        try (Hg all = hg("r", B)) {
            NodeId n2 = S18Support.node(all, 2);
            NodeId n3 = S18Support.node(all, 3);
            assertThat(new String(all.cat().setRevision(n2).setPath("c").call(), StandardCharsets.UTF_8)).isEqualTo("c1\n");
            List<String> mf = new ArrayList<>();
            for (ManifestEntry e : list(all.manifest().setRevision(n2).call())) {
                mf.add(e.path());
            }
            assertThat(mf).containsExactly("a", "b", "c");
            List<String> tree = new ArrayList<>();
            for (var e : list(all.tree().setRevision(n2).call())) {
                tree.add(e.path());
            }
            assertThat(tree).containsExactly("a", "b", "c");
            var ann = all.annotate().setRevision(n2).setPath("c").call();
            assertThat(ann.lineCount()).isEqualTo(1);
            Path out = Files.createTempDirectory(root, "arch");
            all.archive().setRevision(n2).setFormat(ArchiveFormat.FILES).setDestination(out).setMeta(true).call();
            String meta = Files.readString(out.resolve(".hg_archival.txt"));
            assertThat(meta).contains("tag: oldc1");
            assertThat(meta).startsWith("repo: ");
            assertThat(Files.exists(out.resolve("c"))).isTrue();
            for (HgScope sc : new HgScope[] {V, S}) {
                try (Hg h = hg("r", sc)) {
                    assertHidden(() -> h.cat().setRevision(n2).setPath("c").call());
                    assertHidden(() -> list(h.manifest().setRevision(n2).call()));
                    assertHidden(() -> list(h.tree().setRevision(n2).call()));
                    assertHidden(() -> h.annotate().setRevision(n2).setPath("c").call());
                    assertHidden(() -> h.archive().setRevision(n2).setFormat(ArchiveFormat.FILES)
                            .setDestination(Files.createTempDirectory(root, "arch")).call());
                }
            }
            // the .hg_archival.txt of visible revision 3 is the same in every scope
            String ref = null;
            for (HgScope sc : S18Support.ALL) {
                try (Hg h = hg("r", sc)) {
                    Path o = Files.createTempDirectory(root, "arch");
                    h.archive().setRevision(n3).setFormat(ArchiveFormat.FILES).setDestination(o).setMeta(true).call();
                    String m = Files.readString(o.resolve(".hg_archival.txt"));
                    if (ref == null) {
                        ref = m;
                    }
                    assertThat(m).isEqualTo(ref);
                }
            }
        }
    }

    @Test
    void rt19DiffAndStatus() throws Exception {
        try (Hg all = hg("r", B)) {
            NodeId n1 = S18Support.node(all, 1);
            NodeId n2 = S18Support.node(all, 2);
            NodeId n3 = S18Support.node(all, 3);
            List<FileStatus> st = list(all.status().setFrom(n2).setTo(n3).call());
            assertThat(st).hasSize(1);
            assertThat(st.get(0).path()).isEqualTo("c");
            assertThat(st.get(0).status().name()).isEqualTo("MODIFIED");
            List<FileStatus> st2 = list(all.status().setFrom(n1).setTo(n2).call());
            assertThat(st2).hasSize(1);
            assertThat(st2.get(0).status().name()).isEqualTo("ADDED");
            var d = all.diff().setFrom(n2).setTo(n3).call();
            list(d);
            assertThat(d.summary().files()).isEqualTo(1);
            assertThat(d.summary().added()).isEqualTo(1);
            assertThat(d.summary().removed()).isEqualTo(1);
            // RT-20: if either side is a hidden revision, the call succeeds only in B
            NodeId n18 = S18Support.node(all, 18);
            assertThat(list(all.status().setFrom(n2).setTo(n18).call())).isNotEmpty();
            try (Hg s = hg("r", S)) {
                assertHidden(() -> list(s.status().setFrom(n2).setTo(n3).call()));
                assertHidden(() -> s.diff().setFrom(n2).setTo(n3).call());
            }
            try (Hg v = hg("r", V)) {
                assertThatThrownBy(() -> list(v.status().setFrom(n3).setTo(n18).call()))
                        .isInstanceOfSatisfying(HgLookupException.class, x -> assertThat(x.kind()).isEqualTo(HgErrorKind.UNKNOWN));
            }
        }
    }

    private static List<String> tags(Hg h) throws Exception {
        List<String> out = new ArrayList<>();
        for (TagInfo t : h.tags().call()) {
            out.add(t.name() + "->" + revOf(h, t.node()));
        }
        return out;
    }

    private static int revOf(Hg h, NodeId n) throws Exception {
        Hg all = h.includingSecretAndHidden();
        for (int r = 0; r < 64; r++) {
            if (S18Support.node(all, r).equals(n)) {
                return r;
            }
        }
        return -1;
    }

    @Test
    void rt21Tags() throws Exception {
        try (Hg v = hg("r", V); Hg s = hg("r", S); Hg b = hg("r", B)) {
            assertThat(tags(v)).containsExactly("tip->32");
            assertThat(tags(s)).containsExactly("tip->32");
            assertThat(tags(b)).containsExactly("tip->32", "oldc1->2");
            assertThat(v.tags().call().get(0).visibility()).isNull();
            assertThat(s.tags().call().get(0).visibility()).isEqualTo(TagVisibility.PUBLIC);
            List<TagInfo> bt = b.tags().call();
            assertThat(bt.get(0).visibility()).isEqualTo(TagVisibility.PUBLIC);
            assertThat(bt.get(1).visibility()).isEqualTo(TagVisibility.PRIVATE);
        }
    }

    @Test
    void rt22TagsFromHiddenHead() throws Exception {
        try (Hg v = hg("r3", V); Hg s = hg("r3", S); Hg b = hg("r3", B)) {
            assertThat(tags(v)).containsExactly("tip->32");
            assertThat(tags(s)).containsExactly("tip->32");
            assertThat(tags(b)).containsExactly("tip->34", "oldc1->2", "ht->1");
            assertThat(b.tags().call().get(0).visibility()).isEqualTo(TagVisibility.PRIVATE);
        }
    }

    private static List<String> branches(Hg h) throws Exception {
        List<String> out = new ArrayList<>();
        for (BranchHead bh : h.branches().call()) {
            out.add(bh.branch().value() + " " + revOf(h, bh.node()));
        }
        return out;
    }

    @Test
    void rt23Branches() throws Exception {
        for (HgScope sc : S18Support.ALL) {
            try (Hg h = hg("r", sc)) {
                assertThat(branches(h)).containsExactly("default 32");
            }
            try (Hg h = hg("r3", sc)) {
                assertThat(branches(h)).containsExactly("default 32");
            }
        }
        for (HgScope sc : new HgScope[] {V, S}) {
            try (Hg h = hg("r7", sc)) {
                assertThat(branches(h)).containsExactly("default 32");
            }
        }
        try (Hg h = hg("r7", B)) {
            assertThat(branches(h)).containsExactlyInAnyOrder("hb 33", "default 32");
        }
    }

    private static List<Integer> heads(Hg h, String repoAll, String branch) throws Exception {
        List<Integer> out = new ArrayList<>();
        for (BranchHead bh : h.branches().setBranch(new BranchName(branch)).call()) {
            out.add(revOf(h, bh.node()));
        }
        return out;
    }

    @Test
    void rt24Heads() throws Exception {
        try (Hg v = hg("r", V); Hg s = hg("r", S); Hg b = hg("r", B)) {
            assertThat(heads(v, "r", "default")).containsExactly(32, 27, 24, 21, 16, 15, 13, 12, 10, 9, 6);
            assertThat(heads(s, "r", "default")).containsExactly(32, 27, 24, 22, 21, 18, 16, 15, 13, 12, 10, 9, 6);
            assertThat(heads(b, "r", "default")).containsExactly(32, 27, 24, 22, 21, 18, 16, 15, 13, 12, 10, 9, 6);
        }
        try (Hg v = hg("r6", V); Hg s = hg("r6", S); Hg b = hg("r6", B)) {
            assertThat(heads(v, "r6", "default")).containsExactly(32, 27, 16, 15, 13, 12, 10, 9, 6, 3);
            assertThat(heads(s, "r6", "default")).containsExactly(32, 27, 23, 22, 18, 16, 15, 13, 12, 10, 9, 6);
            assertThat(heads(b, "r6", "default")).containsExactly(32, 27, 24, 22, 21, 18, 16, 15, 13, 12, 10, 9, 6);
        }
        for (HgScope sc : S18Support.ALL) {
            try (Hg h = hg("e3", sc)) {
                assertThat(heads(h, "e3", "default")).containsExactly(4, 3);
            }
            try (Hg h = hg("e1", sc)) {
                assertThat(heads(h, "e1", "default")).containsExactly(3);
                assertThat(branches(h)).containsExactly("default 3");
            }
        }
    }

    @Test
    void rt25Bookmarks() throws Exception {
        for (HgScope sc : S18Support.ALL) {
            try (Hg h = hg("r", sc)) {
                List<String> got = new ArrayList<>();
                for (BookmarkInfo bm : h.bookmarks().call()) {
                    got.add(bm.name() + "->" + revOf(h, bm.node()));
                }
                assertThat(got).containsExactlyInAnyOrder("live->23", "pinned->20");
            }
        }
    }

    @Test
    void rt62PhaseAndSecretBookmark() throws Exception {
        try (Hg b = hg("r4", B); Hg s = hg("r4", S); Hg v = hg("r4", V)) {
            NodeId n33 = S18Support.node(b, 33);
            assertThat(b.changesets().addNode(n33).call().get(n33).phase().name()).isEqualTo("SECRET");
            assertThat(v.changesets().addNode(n33).call()).isEmpty();
            assertThat(s.changesets().addNode(n33).call()).isEmpty();
        }
        try (Hg b = hg("r", B)) {
            NodeId n2 = S18Support.node(b, 2);
            assertThat(b.changesets().addNode(n2).call().get(n2).phase().name()).isEqualTo("DRAFT");
        }
    }

    @Test
    void rt68WarmBranchCacheKeepsServedTable() throws Exception {
        Path tmp = S18Support.copy("r3");
        try {
            try (Hg b = S18Support.open(tmp, "r3", B)) {
                b.warmBranchCache().call();
            }
            // branch names in the cache file are written in hex, so the hidden branch hb appears as a "b 6862 " line and the visible branch default as "b 64656661756c74 "
            int checked = 0;
            try (Stream<Path> files = Files.walk(tmp.resolve("r3/.hg/cache"))) {
                for (Path f : (Iterable<Path>) files.filter(Files::isRegularFile)::iterator) {
                    String name = f.getFileName().toString();
                    if (name.equals(io.github.search5.hg4j.internal.query.BranchCache.FILE_NAME)) {
                        String text = Files.readString(f, StandardCharsets.ISO_8859_1);
                        assertThat(text).doesNotContain(" hb").doesNotContain("b 6862 ");
                        assertThat(text).contains("b 64656661756c74 ");
                        checked++;
                    }
                }
            }
            assertThat(checked).as("데워 둔 branch 캐시 파일").isEqualTo(1);
        } finally {
            S18Support.delete(tmp);
        }
    }

    @Test
    void rt71ObsoleteHeadIsNotBranchHead() throws Exception {
        for (HgScope sc : S18Support.ALL) {
            try (Hg h = hg("e1", sc)) {
                assertThat(heads(h, "e1", "default")).containsExactly(3);
            }
        }
        assertThat(S18Support.kind(hg("e1", B), new Rev(4))).isEqualTo("OK");
    }
}
