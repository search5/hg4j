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
import io.github.search5.hg4j.model.MergeOutcome;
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

/**
 * S03 H-26b (implementation test item): in commit and tag, the lock hooks run before {@code precommit} and {@code pretag}, and also run when {@code precommit} rejects;
 * in in-memory merge, graft and squash, {@code precommit} and {@code commit} do not run. And H-24: {@code rollback -n} runs two lock hooks.
 */
class S03HookOrderGapTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);
    private static final List<String> NAMES = List.of("prewlock", "prelock", "precommit", "pretag", "pretxnopen", "pretxncommit", "pretxnclose",
            "txnclose", "commit", "tag");

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static FileChange put(String path, String text) {
        return new FileChange.Put(path, FileContent.of(text.getBytes(StandardCharsets.UTF_8)), null);
    }

    private static String hooksRc(String precommitExit) {
        StringBuilder sb = new StringBuilder("[hooks]\n");
        for (String n : NAMES) {
            sb.append(n).append(" = echo ").append(n).append(" >> .hg/hooklog").append(n.equals("precommit") ? precommitExit : "").append('\n');
        }
        return sb.toString();
    }

    private static List<String> take(Path repo) throws Exception {
        Path log = repo.resolve(".hg/hooklog");
        List<String> l = Files.exists(log) ? Files.readAllLines(log) : List.of();
        Files.deleteIfExists(log);
        return new ArrayList<>(l);
    }

    private static NodeId commit(Hg hg, ParentSpec p, String msg, FileChange... ch) throws Exception {
        var c = hg.commit().setParent(p).setUser(USER).setMessage(msg).setDate(WHEN);
        for (FileChange f : ch) {
            c.addChange(f);
        }
        return c.call().node();
    }

    @Test
    void S03_H_26b_커밋과_태그는_잠금_훅이_precommit_pretag_앞이고_병합_graft_squash_는_precommit_commit_이_없다() throws Exception {
        Path w = SafeFiles.newTempDir("s03h26b");
        try {
            Path repo = w.resolve("r");
            Hg.init().setDirectory(repo).setOptions(options()).call().close();
            NodeId base;
            NodeId x;
            NodeId y;
            try (Hg hg = Hg.open(repo, options())) {
                base = commit(hg, new ParentSpec.Root(), "base", put("a", "a\n"));
                x = commit(hg, new ParentSpec.Node(base), "x", put("x", "x\n"));
                y = commit(hg, new ParentSpec.Node(base), "y", put("y", "y\n"));
            }
            Files.writeString(repo.resolve(".hg/hgrc"), hooksRc(""));
            try (Hg hg = Hg.open(repo, options())) {
                take(repo);
                // commit
                NodeId c = commit(hg, new ParentSpec.Node(base), "c", put("c", "c\n"));
                List<String> commitLog = take(repo);
                assertThat(commitLog.subList(0, 3)).containsExactly("prewlock", "prelock", "precommit");
                assertThat(commitLog.indexOf("pretxnopen")).isGreaterThan(commitLog.indexOf("precommit"));
                assertThat(commitLog).containsOnlyOnce("prewlock", "prelock", "precommit", "pretxnopen", "pretxncommit", "pretxnclose", "txnclose", "commit");
                // tag
                hg.tag().setNames(List.of("v1")).setTarget(base).setParent(new ParentSpec.Node(c)).setUser(USER).setMessage("tag").setDate(WHEN).call();
                List<String> tagLog = take(repo);
                assertThat(tagLog.subList(0, 2)).containsExactly("prewlock", "prelock");
                assertThat(tagLog).contains("pretag", "precommit");
                assertThat(tagLog.indexOf("pretag")).isGreaterThan(1);
                assertThat(tagLog.indexOf("pretxnopen")).isGreaterThan(tagLog.indexOf("precommit"));
                // merge (in-memory): no precommit or commit
                MergeOutcome m = hg.merge().setP1(x).setP2(y).setUser(USER).setMessage("m").setDate(WHEN).call();
                assertThat(m).isInstanceOf(MergeOutcome.Created.class);
                List<String> mergeLog = take(repo);
                assertThat(mergeLog.subList(0, 3)).containsExactly("prewlock", "prelock", "pretxnopen");
                assertThat(mergeLog).doesNotContain("precommit", "commit", "pretag", "tag");
                // graft: no precommit or commit
                var graft = hg.graft().setDestination(x).setSources(List.of(y)).setUser(USER).setDate(WHEN).call();
                assertThat(graft).isInstanceOf(io.github.search5.hg4j.model.GraftOutcome.Applied.class);
                List<String> graftLog = take(repo);
                assertThat(graftLog.subList(0, 3)).containsExactly("prewlock", "prelock", "pretxnopen");
                assertThat(graftLog).doesNotContain("precommit", "commit");
                // squash
                NodeId z = commit(hg, new ParentSpec.Node(base), "z", put("z", "z\n"));
                take(repo);
                var sq = hg.squash().setP1(x).setP2(z).setUser(USER).setMessage("sq").setDate(WHEN).call();
                assertThat(sq).isInstanceOf(MergeOutcome.Created.class);
                List<String> sqLog = take(repo);
                assertThat(sqLog.subList(0, 3)).containsExactly("prewlock", "prelock", "pretxnopen");
                assertThat(sqLog).doesNotContain("precommit", "commit");
            }
        } finally {
            SafeFiles.deleteTree(w);
        }
    }

    @Test
    void S03_H_26b_precommit_을_거절해도_잠금_훅은_이미_돌았고_잠금은_놓는다() throws Exception {
        Path w = SafeFiles.newTempDir("s03h26c");
        try {
            Path repo = w.resolve("r");
            Hg.init().setDirectory(repo).setOptions(options()).call().close();
            NodeId base;
            try (Hg hg = Hg.open(repo, options())) {
                base = commit(hg, new ParentSpec.Root(), "base", put("a", "a\n"));
            }
            Files.writeString(repo.resolve(".hg/hgrc"), hooksRc("; exit 1"));
            try (Hg hg = Hg.open(repo, options())) {
                take(repo);
                assertThatThrownBy(() -> commit(hg, new ParentSpec.Node(base), "c", put("c", "c\n"))).isInstanceOfSatisfying(HgException.class,
                        e -> assertThat(e.kind()).isEqualTo(HgErrorKind.HOOK));
                assertThat(take(repo)).containsExactly("prewlock", "prelock", "precommit");
                assertThat(Files.exists(repo.resolve(".hg/wlock"))).isFalse();
                assertThat(Files.exists(repo.resolve(".hg/store/lock"))).isFalse();
                assertThat(hg.tip().call()).isEqualTo(base);
            }
        } finally {
            SafeFiles.deleteTree(w);
        }
    }

    @Test
    void S03_H_24_rollback_n_은_잠금_훅_두_개를_돌고_저장소는_그대로이다() throws Exception {
        Path w = SafeFiles.newTempDir("s03h24");
        try {
            Path repo = w.resolve("r");
            Hg.init().setDirectory(repo).setOptions(options()).call().close();
            NodeId two;
            try (Hg hg = Hg.open(repo, options())) {
                NodeId base = commit(hg, new ParentSpec.Root(), "base", put("a", "a\n"));
                two = commit(hg, new ParentSpec.Node(base), "two", put("b", "b\n"));
            }
            Files.writeString(repo.resolve(".hg/hgrc"), hooksRc(""));
            try (Hg hg = Hg.open(repo, options())) {
                take(repo);
                hg.rollback().setDryRun(true).call();
                assertThat(take(repo)).containsExactly("prewlock", "prelock");
                assertThat(hg.tip().call()).isEqualTo(two);
            }
        } finally {
            SafeFiles.deleteTree(w);
        }
    }
}
