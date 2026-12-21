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

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.model.BranchHead;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** Gap-filling tests for S14: C-23a, C-34, P-5, H-9 and H-4 (a rejecting precommit hook). Library-only tests that do not need real hg. */
class S14SpecGapTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static FileChange put(String path, String text) {
        return new FileChange.Put(path, FileContent.of(text.getBytes(StandardCharsets.UTF_8)), null);
    }

    private static NodeId commit(Hg hg, ParentSpec p, String msg, FileChange... changes) throws Exception {
        var c = hg.commit().setParent(p).setUser(USER).setMessage(msg).setDate(WHEN);
        for (FileChange f : changes) {
            c.addChange(f);
        }
        return c.call().node();
    }

    private static List<NodeId> heads(Hg hg) throws Exception {
        List<NodeId> out = new ArrayList<>();
        for (BranchHead h : hg.branches().setBranch(new io.github.search5.hg4j.BranchName("default")).call()) {
            out.add(h.node());
        }
        return out;
    }

    @Test
    void S14_C_23a_같은_node_위의_두_커밋은_둘_다_성공해_head_가_둘이_된다() throws Exception {
        Path w = SafeFiles.newTempDir("s14c23a");
        try (Hg hg = Hg.init().setDirectory(w.resolve("r")).setOptions(options()).call()) {
            NodeId base = commit(hg, new ParentSpec.Root(), "base", put("a", "a\n"));
            NodeId x = commit(hg, new ParentSpec.Node(base), "x", put("x", "x\n"));
            NodeId y = commit(hg, new ParentSpec.Node(base), "y", put("y", "y\n"));
            assertThat(heads(hg)).containsExactlyInAnyOrder(x, y);
        } finally {
            SafeFiles.deleteTree(w);
        }
    }

    @Test
    void S14_C_34_변화_없는_커밋은_NOCHANGE_이고_ui_allowemptycommit_은_allow_empty_와_같다() throws Exception {
        Path w = SafeFiles.newTempDir("s14c34");
        try {
            Path repo = w.resolve("r");
            try (Hg hg = Hg.init().setDirectory(repo).setOptions(options()).call()) {
                NodeId base = commit(hg, new ParentSpec.Root(), "base", put("a", "a\n"));
                var empty = hg.commit().setParent(new ParentSpec.Node(base)).setUser(USER).setMessage("e").setDate(WHEN);
                assertThatThrownBy(empty::call).isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.NOCHANGE));
                // a differing extra alone is not a change
                var extraOnly = hg.commit().setParent(new ParentSpec.Node(base)).setUser(USER).setMessage("e").setDate(WHEN).addExtra("k", new byte[] {1});
                assertThatThrownBy(extraOnly::call).isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.NOCHANGE));
                // re-submitting identical content is not a change either
                var same = hg.commit().setParent(new ParentSpec.Node(base)).setUser(USER).setMessage("e").setDate(WHEN).addChange(put("a", "a\n"));
                assertThatThrownBy(same::call).isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.NOCHANGE));
            }
            Files.writeString(repo.resolve(".hg/hgrc"), "[ui]\nallowemptycommit = true\n");
            try (Hg hg = Hg.open(repo, options())) {
                NodeId base = hg.tip().call();
                NodeId e = commit(hg, new ParentSpec.Node(base), "e");
                assertThat(e).isNotEqualTo(base);
            }
        } finally {
            SafeFiles.deleteTree(w);
        }
    }

    @Test
    void S14_P_5_hgtags_hgsigs_hgignore_hgeol_hglfs_는_보통_파일로_받는다() throws Exception {
        Path w = SafeFiles.newTempDir("s14p5");
        try (Hg hg = Hg.init().setDirectory(w.resolve("r")).setOptions(options()).call()) {
            NodeId base = commit(hg, new ParentSpec.Root(), "base", put("a", "a\n"));
            for (String name : new String[] {".hgsigs", ".hgignore", ".hgeol", ".hglfs", ".hgtags"}) {
                NodeId n = commit(hg, new ParentSpec.Node(base), name, put(name, name.equals(".hgtags") ? "" : "# x\n"));
                var changed = hg.changesets().addNode(n).call().get(n).files();
                assertThat(changed).as(name).containsExactly(name);
            }
        } finally {
            SafeFiles.deleteTree(w);
        }
    }

    @Test
    void S14_H_9_남은_journal_이면_커밋과_태그를_ABANDONED_로_거절하고_저장소는_불변() throws Exception {
        Path w = SafeFiles.newTempDir("s14h9");
        try {
            Path repo = w.resolve("r");
            NodeId base;
            try (Hg hg = Hg.init().setDirectory(repo).setOptions(options()).call()) {
                base = commit(hg, new ParentSpec.Root(), "base", put("a", "a\n"));
            }
            Files.writeString(repo.resolve(".hg/store/journal"), "data/a.i\u00000\n");
            try (Hg hg = Hg.open(repo, options())) {
                var c = hg.commit().setParent(new ParentSpec.Node(base)).setUser(USER).setMessage("x").setDate(WHEN).addChange(put("b", "b\n"));
                assertThatThrownBy(c::call).isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.ABANDONED));
                var t = hg.tag().setNames(List.of("v1")).setTarget(base).setParent(new ParentSpec.Node(base)).setUser(USER).setMessage("tag").setDate(WHEN);
                assertThatThrownBy(t::call).isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.ABANDONED));
                assertThat(hg.tip().call()).isEqualTo(base);
            }
        } finally {
            SafeFiles.deleteTree(w);
        }
    }

    @Test
    void S14_H_4_거절하는_precommit_에서도_잠금_훅_prewlock_prelock_은_이미_돈_뒤이고_pretxnopen_은_돌지_않는다() throws Exception {
        Path w = SafeFiles.newTempDir("s14h4");
        try {
            Path repo = w.resolve("r");
            NodeId base;
            try (Hg hg = Hg.init().setDirectory(repo).setOptions(options()).call()) {
                base = commit(hg, new ParentSpec.Root(), "base", put("a", "a\n"));
            }
            Files.writeString(repo.resolve(".hg/hgrc"), "[hooks]\nprewlock = echo prewlock >> .hg/hooklog\nprelock = echo prelock >> .hg/hooklog\n"
                    + "precommit = echo precommit >> .hg/hooklog; exit 1\npretxnopen = echo pretxnopen >> .hg/hooklog\n");
            try (Hg hg = Hg.open(repo, options())) {
                var c = hg.commit().setParent(new ParentSpec.Node(base)).setUser(USER).setMessage("x").setDate(WHEN).addChange(put("b", "b\n"));
                assertThatThrownBy(c::call).isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.HOOK));
                assertThat(hg.tip().call()).isEqualTo(base);
            }
            assertThat(Files.readAllLines(repo.resolve(".hg/hooklog"))).containsExactly("prewlock", "prelock", "precommit");
        } finally {
            SafeFiles.deleteTree(w);
        }
    }
}
