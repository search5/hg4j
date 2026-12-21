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
package io.github.search5.hg4j.internal.merge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.BranchName;
import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.model.MergeOutcome;
import io.github.search5.hg4j.write.BookmarkExpectation;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.Landing;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S13 C-1, S14 C-28~C-30, S16 E-2: merge, squash and graft validate user-supplied text the same way commit and tag do. A NUL in the user,
 * or an unpaired surrogate in the user, description, branch, bookmark, extra key or conflict-marker label, would be stored as {@code ?}, so the operation is rejected and the repository is left unchanged.
 */
class MergeInputTextTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static NodeId put(Hg hg, ParentSpec p, String msg, String path, String text) throws Exception {
        return hg.commit().setParent(p).setUser(USER).setMessage(msg).setDate(WHEN)
                .addChange(new FileChange.Put(path, FileContent.of(text.getBytes(StandardCharsets.UTF_8)), null)).call().node();
    }

    private static void kind(org.assertj.core.api.ThrowableAssert.ThrowingCallable c, HgErrorKind k, String what) {
        assertThatThrownBy(c).as(what).isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).as(what).isEqualTo(k));
    }

    @Test
    void 병합류는_사용자와_글_입력의_NUL_과_짝_없는_서로게이트를_거절한다() throws Exception {
        Path work = SafeFiles.newTempDir("mgin");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options()).call()) {
            NodeId base = put(hg, new ParentSpec.Root(), "base", "a", "1\n");
            NodeId o = put(hg, new ParentSpec.Node(base), "ours", "b", "o\n");
            NodeId t = put(hg, new ParentSpec.Node(base), "theirs", "c", "t\n");
            String before = MergePublicApiTest.snapshot(work.resolve("r"));
            for (boolean dry : new boolean[] {true, false}) {
                String d = dry ? " dry" : "";
                for (String bad : new String[] {"a\0b", "a\ud800b"}) {
                    kind(() -> hg.merge().setP1(o).setP2(t).setUser(new HgUser(bad)).setMessage("m").setDate(WHEN).setDryRun(dry).call(),
                            HgErrorKind.USER, "merge user" + d);
                    kind(() -> hg.squash().setP1(o).setP2(t).setUser(new HgUser(bad)).setMessage("m").setDate(WHEN).setDryRun(dry).call(),
                            HgErrorKind.USER, "squash user" + d);
                    kind(() -> hg.graft().setDestination(o).setSources(List.of(t)).setUser(new HgUser(bad)).setDate(WHEN).setDryRun(dry).call(),
                            HgErrorKind.USER, "graft user" + d);
                }
                String s = "a\udc00b";
                kind(() -> hg.merge().setP1(o).setP2(t).setUser(USER).setMessage(s).setDate(WHEN).setDryRun(dry).call(), HgErrorKind.MESSAGE,
                        "merge message" + d);
                kind(() -> hg.squash().setP1(o).setP2(t).setUser(USER).setMessage(s).setDate(WHEN).setDryRun(dry).call(), HgErrorKind.MESSAGE,
                        "squash message" + d);
                kind(() -> hg.merge().setP1(o).setP2(t).setUser(USER).setMessage("m").setDate(WHEN).setBranch(new BranchName(s)).setDryRun(dry)
                        .call(), HgErrorKind.BRANCH, "merge branch" + d);
                kind(() -> hg.merge().setP1(o).setP2(t).setUser(USER).setMessage("m").setDate(WHEN).addExtra(s, new byte[0]).setDryRun(dry)
                        .call(), HgErrorKind.EXTRA, "merge extra" + d);
                Landing l = new Landing(s, new BookmarkExpectation.Absent(), false, null);
                kind(() -> hg.merge().setP1(o).setP2(t).setUser(USER).setMessage("m").setDate(WHEN).setLanding(l).setDryRun(dry).call(),
                        HgErrorKind.BOOKMARK, "merge bookmark" + d);
                kind(() -> hg.graft().setDestination(o).setSources(List.of(t)).setUser(USER).setDate(WHEN).setLanding(l).setDryRun(dry).call(),
                        HgErrorKind.BOOKMARK, "graft bookmark" + d);
                kind(() -> hg.merge().setP1(o).setP2(t).setUser(USER).setMessage("m").setDate(WHEN).setMarkerLabels(s, "x").setDryRun(dry).call(),
                        HgErrorKind.CONFIG, "merge label" + d);
                kind(() -> hg.squash().setP1(o).setP2(t).setUser(USER).setMessage("m").setDate(WHEN).setMarkerLabels("x", s).setDryRun(dry)
                        .call(), HgErrorKind.CONFIG, "squash label" + d);
                kind(() -> hg.graft().setDestination(o).setSources(List.of(t)).setUser(USER).setDate(WHEN).setMarkerLabels(s, "x").setDryRun(dry)
                        .call(), HgErrorKind.CONFIG, "graft label" + d);
            }
            // the commit and bookmark commands use the same names (S16 E-2)
            kind(() -> hg.bookmark().setName("a\ud800").setTarget(o).call(), HgErrorKind.BOOKMARK, "bookmark name");
            kind(() -> hg.commit().setParent(new ParentSpec.Node(o)).setUser(USER).setMessage("m").setDate(WHEN).setBookmark("a\ud800",
                    new BookmarkExpectation.Absent()).setAllowEmpty(true).call(), HgErrorKind.BOOKMARK, "commit bookmark");
            kind(() -> hg.treeMerge().setOurs(o).setTheirs(t).setMarkerLabels("a\ud800", "x").call(), HgErrorKind.CONFIG, "tree label");
            assertThat(MergePublicApiTest.snapshot(work.resolve("r"))).isEqualTo(before);
            // valid text, including non-ASCII, merges unchanged
            var r = hg.merge().setP1(o).setP2(t).setUser(new HgUser("김 <k@x>")).setMessage("합치기").setDate(WHEN).call();
            assertThat(r).isInstanceOf(MergeOutcome.Created.class);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
