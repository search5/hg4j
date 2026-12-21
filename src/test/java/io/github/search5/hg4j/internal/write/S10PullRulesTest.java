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
package io.github.search5.hg4j.internal.write;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.RepoState;
import io.github.search5.hg4j.model.PullResult;
import io.github.search5.hg4j.model.SkippedBookmark;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.BitSet;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * S10 5.4 B-50 and B-51 (implementation test items outside the reference results): the numeric suffix 1 to 99 given to a
 * divergent bookmark name on pull, and the suffix form for names ending in {@code @}. Uses the S10 {@code repos.tar.xz} bundle
 * and a local pull; no {@code hg} binary is needed.
 */
class S10PullRulesTest {
    private static final HexFormat HEX = HexFormat.of();

    private static BitSet ancestors(RepoState st, int r) {
        BitSet a = new BitSet();
        java.util.ArrayDeque<Integer> q = new java.util.ArrayDeque<>();
        q.add(r);
        a.set(r);
        while (!q.isEmpty()) {
            int x = q.poll();
            for (int p : new int[] {st.revlog().p1(x), st.revlog().p2(x)}) {
                if (p >= 0 && !a.get(p)) {
                    a.set(p);
                    q.add(p);
                }
            }
        }
        return a;
    }

    private static String line(byte[] node, String name) {
        return HEX.formatHex(node) + " " + name + "\n";
    }

    /** When all 99 numbered names are taken, pull only reports a skipped bookmark and leaves the bookmarks file unchanged. */
    @Test
    void 번호_99개가_차면_경고만_남기고_bookmarks_는_바뀌지_않는다() throws Exception {
        var bundle = Vectors.bundle("S10", "repos.tar.xz");
        Path srcRoot = bundle.freshCopy("wide");
        Path dstRoot = bundle.freshCopy("wide");
        try {
            Path src = srcRoot.resolve("wide");
            Path dst = dstRoot.resolve("wide");
            RepoState st = RepoState.of(OpenRepo.open(dst, HgEnvironment.builder().build()));
            int a = -1;
            int r = -1;
            outer:
            for (int i = 0; i < st.revlog().count(); i++) {
                for (int j = i + 1; j < st.revlog().count(); j++) {
                    if (st.isVisible(i, io.github.search5.hg4j.HgScope.VISIBLE) && st.isVisible(j, io.github.search5.hg4j.HgScope.VISIBLE) && !ancestors(st, j).get(i) && !ancestors(st, i).get(j)) {
                        a = i;
                        r = j;
                        break outer;
                    }
                }
            }
            assertThat(a).isGreaterThanOrEqualTo(0);
            byte[] local = st.revlog().node(a);
            byte[] remote = st.revlog().node(r);
            byte[] other = st.revlog().node(0);
            StringBuilder mine = new StringBuilder(line(local, "x"));
            for (int k = 1; k <= 99; k++) {
                mine.append(line(other, "x@" + k));
            }
            Files.writeString(dst.resolve(".hg/bookmarks"), sorted(mine.toString()), StandardCharsets.UTF_8);
            Files.writeString(src.resolve(".hg/bookmarks"), line(remote, "x"), StandardCharsets.UTF_8);
            byte[] before = Files.readAllBytes(dst.resolve(".hg/bookmarks"));
            HgEnvironment env = HgEnvironment.builder()
                    .addressPolicy(AddressPolicy.builder().allowLocalSources(true).build()).build();
            try (Hg hg = Hg.open(dst, OpenOptions.defaults().environment(env))) {
                PullResult res = hg.pull().setSource(src.toString()).call();
                assertThat(res.skippedBookmarks()).extracting(SkippedBookmark::name, SkippedBookmark::reason)
                        .containsExactly(org.assertj.core.groups.Tuple.tuple("x", SkippedBookmark.Reason.DIVERGENT_NUMBER_EXHAUSTED));
            }
            assertThat(Files.readAllBytes(dst.resolve(".hg/bookmarks"))).isEqualTo(before);
        } finally {
            SafeFiles.deleteTree(srcRoot);
            SafeFiles.deleteTree(dstRoot);
        }
    }

    /** Sorts lines by name bytes, the order of the bookmarks file (B-36). */
    private static String sorted(String text) {
        return text.lines().sorted((x, y) -> x.substring(41).compareTo(y.substring(41))).map(l -> l + "\n")
                .collect(java.util.stream.Collectors.joining());
    }

    /** The suffix is the smallest unused number, and a name ending in {@code @} gets the number appended directly after it. */
    @Test
    void 번호는_비어_있는_가장_작은_수이고_이름이_골_이면_골_다음에_붙인다() throws Exception {
        var bundle = Vectors.bundle("S10", "repos.tar.xz");
        Path srcRoot = bundle.freshCopy("wide");
        Path dstRoot = bundle.freshCopy("wide");
        try {
            Path src = srcRoot.resolve("wide");
            Path dst = dstRoot.resolve("wide");
            RepoState st = RepoState.of(OpenRepo.open(dst, HgEnvironment.builder().build()));
            int a = -1;
            int r = -1;
            outer:
            for (int i = 0; i < st.revlog().count(); i++) {
                for (int j = i + 1; j < st.revlog().count(); j++) {
                    if (st.isVisible(i, io.github.search5.hg4j.HgScope.VISIBLE) && st.isVisible(j, io.github.search5.hg4j.HgScope.VISIBLE) && !ancestors(st, j).get(i) && !ancestors(st, i).get(j)) {
                        a = i;
                        r = j;
                        break outer;
                    }
                }
            }
            byte[] local = st.revlog().node(a);
            byte[] remote = st.revlog().node(r);
            // name m goes to m@2 because m@1 is already bound to another revision
            byte[] other = st.revlog().node(0);
            Files.writeString(dst.resolve(".hg/bookmarks"),
                    sorted(line(local, "@") + line(local, "b@") + line(local, "n") + line(local, "m") + line(other, "m@1")),
                    StandardCharsets.UTF_8);
            Files.writeString(src.resolve(".hg/bookmarks"),
                    sorted(line(remote, "@") + line(remote, "b@") + line(remote, "n") + line(remote, "m")), StandardCharsets.UTF_8);
            HgEnvironment env = HgEnvironment.builder()
                    .addressPolicy(AddressPolicy.builder().allowLocalSources(true).build()).build();
            try (Hg hg = Hg.open(dst, OpenOptions.defaults().environment(env))) {
                hg.pull().setSource(src.toString()).call();
            }
            String got = Files.readString(dst.resolve(".hg/bookmarks"), StandardCharsets.UTF_8);
            assertThat(got).contains(" @1\n").doesNotContain(" @@1\n").contains(" b@@1\n").contains(" n@1\n")
                    .contains(" m@2\n").contains(line(other, "m@1"));
        } finally {
            SafeFiles.deleteTree(srcRoot);
            SafeFiles.deleteTree(dstRoot);
        }
    }
}
