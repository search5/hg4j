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
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.Phase;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.CommitResult;
import io.github.search5.hg4j.model.SignResult;
import io.github.search5.hg4j.write.BookmarkExpectation;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Integration test: creates a repository through the public API (init), then performs a commit, a tag, a signed commit, a phase change and
 * a bookmark in sequence on that one repository, and reads the result with real hg using {@code verify}, {@code log},
 * {@code bookmarks} and {@code cat}. It also checks that a signed commit goes through the S14 commit engine (continued writing on the same
 * handle, hook order, the exception for a whitespace-only description).
 */
class S10S12S14PublicApiTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);
    /** Signature bytes holding only a signature packet header (building the signature line looks only at the packet header, V-9). hg's verify and log do not read the signature content. */
    private static final byte[] FAKE_SIGNATURE = {(byte) 0x88, 4, 3, 0, 0, 0};

    private static OpenOptions options(Map<String, String> extra) {
        Map<String, String> env = new java.util.LinkedHashMap<>(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"));
        env.putAll(extra);
        return OpenOptions.defaults().environment(HgEnvironment.builder().environmentVariables(env).build());
    }

    private static FileChange put(String path, String text) {
        return new FileChange.Put(path, FileContent.of(text.getBytes(StandardCharsets.UTF_8)), null);
    }

    @Test
    void 커밋_태그_서명_phase_bookmark_를_이어서_한_저장소를_실제_hg_가_읽는다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("s10s12s14");
        try {
            Path dir = work.resolve("repo");
            Path trace = work.resolve("hooks.log");
            String hookCmd = "echo $HG_HOOKTYPE >> " + trace;
            Map<String, String> hooks = Map.of("HG_TEST", "1");
            String[] firstNode = new String[1];
            Hg.init().setDirectory(dir).setOptions(options(hooks)).call().close();
            Files.writeString(dir.resolve(".hg/hgrc"), "[hooks]\nprecommit.t = " + hookCmd + "\npretxnopen.t = " + hookCmd
                    + "\npretxncommit.t = " + hookCmd + "\ncommit.t = " + hookCmd + "\n");
            try (Hg hg = Hg.open(dir, options(hooks))) {
                CommitResult c1 = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("first").setDate(WHEN)
                        .setBookmark("main", new BookmarkExpectation.Absent()).addChange(put("a.txt", "a\n")).call();
                CommitResult c2 = hg.commit().setParent(new ParentSpec.Bookmark("main"))
                        .setBookmark("main", new BookmarkExpectation.At(c1.node())).setUser(USER).setMessage("second").setDate(WHEN)
                        .addChange(put("b.txt", "b\n")).call();
                firstNode[0] = c1.node().toString();
                Files.deleteIfExists(trace);
                // signed commit: writing continues right away on the same handle. A whitespace-only description is not rejected (S12 exception), whereas a regular commit rejects it (S14 C-30).
                SignResult s = hg.sign().setParent(new ParentSpec.Bookmark("main")).setTargets(List.of(c1.node()))
                        .setSignatures(List.of(FAKE_SIGNATURE)).setUser(USER).setMessage("  ").setDate(WHEN)
                        .setBookmark("main", new BookmarkExpectation.At(c2.node())).call();
                assertThat(s.alreadyExisted()).isFalse();
                assertThat(s.bookmarkMoves()).hasSize(1);
                assertThat(Files.readAllLines(trace)).containsExactly("precommit", "pretxnopen", "pretxncommit", "commit");
                assertThatThrownBy(() -> hg.commit().setParent(new ParentSpec.Bookmark("main")).setUser(USER).setMessage("  ")
                        .setDate(WHEN).addChange(put("c.txt", "c\n")).call()).isInstanceOfSatisfying(HgRejectedException.class,
                                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.MESSAGE));
                // tag, phase and bookmark after the signed commit
                hg.tag().setParent(new ParentSpec.Bookmark("main")).setNames(List.of("v1")).setTarget(c1.node())
                        .setBookmark("main", new BookmarkExpectation.At(s.node())).setUser(USER).setDate(WHEN).call();
                hg.phase().setRevisions(List.of(c1.node())).setPhase(Phase.PUBLIC).call();
                hg.bookmark().setName("release").setTarget(c2.node()).call();
                assertThat(hg.verify().call().ok()).isTrue();
            }
            TestHg.Out v = TestHg.run(dir, "verify", "-q");
            assertThat(v.rc()).as(v.out()).isZero();
            assertThat(TestHg.run(dir, "log", "-r", "0:3", "-T", "{rev}:{phase}:{bookmarks}:{desc|firstline}\n").out().lines().toList())
                    .startsWith("0:public::first", "1:draft:release:second", "2:draft::")
                    .anyMatch(l -> l.startsWith("3:draft:main:Added tag v1"));
            assertThat(TestHg.run(dir, "tags", "-T", "{tag}\n").out()).contains("v1");
            assertThat(TestHg.run(dir, "bookmarks", "-T", "{bookmark}\n").out()).contains("main").contains("release");
            TestHg.Out sigs = TestHg.run(dir, "cat", "-r", "2", ".hgsigs");
            assertThat(sigs.out()).startsWith(firstNode[0] + " 0 ");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
