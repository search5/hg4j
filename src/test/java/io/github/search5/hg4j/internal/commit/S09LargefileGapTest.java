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
package io.github.search5.hg4j.internal.commit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.MergeOutcome;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** Gap-filling tests for S09: L-18b (the 8 MiB limit on {@code .hglfs}), G-12 (editing, deleting and renaming a largefile in an in-memory commit goes through its standin), and G-10 (a standin changed differently on both sides conflicts). Parts of it need hg. */
class S09LargefileGapTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static String commit(Hg hg, String parent, FileChange... changes) throws Exception {
        var c = hg.commit().setParent(parent == null ? new ParentSpec.Root() : new ParentSpec.Node(NodeId.fromHex(parent))).setUser(USER)
                .setMessage("m").setDate(WHEN);
        for (FileChange f : changes) {
            c.addChange(f);
        }
        return c.call().node().toHex();
    }

    private static FileChange put(String path, String content) {
        return new FileChange.Put(path, FileContent.of(content.getBytes(StandardCharsets.ISO_8859_1)), null);
    }

    private static String sha1(String s) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(s.getBytes(StandardCharsets.ISO_8859_1)));
    }

    // ---- S09 L-18b: a {@code .hglfs} text above 8 MiB makes any commit that would create a revision fail with `.hglfs is too large`; exactly 8 MiB is accepted
    @Test
    void l18bAnHglfsAbove8MiBRefusesTheCommitAndExactly8MiBIsAccepted() throws Exception {
        Path work = SafeFiles.newTempDir("s09gap");
        try {
            Path dir = work.resolve("r");
            Hg.init().setDirectory(dir).setOptions(options()).call().close();
            Files.writeString(dir.resolve(".hg/hgrc"), "[extensions]\nlfs =\n");
            String line = "#" + "x".repeat(62) + "\n"; // 64 bytes
            String exact = line.repeat((8 << 20) / 64);
            assertThat(exact.length()).isEqualTo(8 << 20);
            try (Hg hg = Hg.open(dir, options())) {
                assertThatThrownBy(() -> commit(hg, null, put(".hglfs", exact + "\n"), put("a.txt", "a\n")))
                        .hasMessageContaining(".hglfs is too large");
                assertThat(Files.exists(dir.resolve(".hg/store/00changelog.i")) ? Files.size(dir.resolve(".hg/store/00changelog.i")) : 0L).as("저장소는 그대로").isZero();
                String ok = commit(hg, null, put(".hglfs", exact), put("a.txt", "a\n"));
                assertThat(ok).hasSize(40);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static String files(Path dir, String node, String kw) throws Exception {
        return TestHg.run(dir, "log", "-r", node, "-T", "{" + kw + "}").out();
    }

    // ---- S09 G-12: when an in-memory commit edits a path and the parent has {@code .hglf/<path>}, the standin is edited and no plain file is created; deletes and renames likewise act on the standin
    @Test
    void g12MemoryCommitEditsDeletesAndRenamesThroughTheStandin() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path copy = vectors.Vectors.bundle("S14", "repos.tar.xz").freshCopy("large");
        try {
            Path dir = copy.resolve("large");
            Files.writeString(dir.resolve(".hg/hgrc"), "[extensions]\nlargefiles =\n[largefiles]\npatterns = *.big\nminsize = 1\n");
            String tip = TestHg.run(dir, "log", "-r", "tip", "-T", "{node}").out();
            try (Hg hg = Hg.open(dir, options())) {
                String edited = commit(hg, tip, put("big", "brand new large content\n"));
                assertThat(files(dir, edited, "file_mods")).isEqualTo(".hglf/big");
                assertThat(TestHg.run(dir, "manifest", "-r", edited).out().lines().toList()).doesNotContain("big");
                assertThat(TestHg.run(dir, "cat", "-r", edited, ".hglf/big").out().strip()).isEqualTo(sha1("brand new large content\n"));
                assertThat(Files.isRegularFile(dir.resolve(".hg/largefiles").resolve(sha1("brand new large content\n")))).as("새 내용을 객체로 저장").isTrue();

                String deleted = commit(hg, tip, new FileChange.Delete("big"));
                assertThat(files(dir, deleted, "file_dels")).isEqualTo(".hglf/big");
                assertThat(TestHg.run(dir, "manifest", "-r", deleted).out()).doesNotContain("big");

                String renamed = commit(hg, tip, new FileChange.Rename("big", "moved.big", null, null));
                assertThat(files(dir, renamed, "file_adds")).isEqualTo(".hglf/moved.big");
                assertThat(files(dir, renamed, "file_dels")).isEqualTo(".hglf/big");
                assertThat(TestHg.run(dir, "manifest", "-r", renamed).out().lines().toList()).doesNotContain("moved.big", "big");
            }
            TestHg.Out v = TestHg.run(dir, "verify", "-q");
            assertThat(v.rc()).as(v.out()).isZero();
        } finally {
            SafeFiles.deleteTree(copy);
        }
    }

    // ---- S09 G-10: a standin is a 41-byte text, so when both sides change it differently no line-merge result is produced and the merge reports a conflict (the conflict path is the standin path {@code .hglf/<path>})
    @Test
    void g10StandinsChangedDifferentlyOnBothSidesConflictAndNoMergeResultIsMade() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path copy = vectors.Vectors.bundle("S14", "repos.tar.xz").freshCopy("large");
        try {
            Path dir = copy.resolve("large");
            Files.writeString(dir.resolve(".hg/hgrc"), "[extensions]\nlargefiles =\n[largefiles]\npatterns = *.big\nminsize = 1\n");
            String tip = TestHg.run(dir, "log", "-r", "tip", "-T", "{node}").out();
            try (Hg hg = Hg.open(dir, options())) {
                String ours = commit(hg, tip, put("big", "ours content\n"));
                String theirs = commit(hg, tip, put("big", "theirs content\n"));
                long before = Files.size(dir.resolve(".hg/store/00changelog.i"));
                MergeOutcome out = hg.merge().setP1(NodeId.fromHex(ours)).setP2(NodeId.fromHex(theirs)).setUser(USER).setMessage("m")
                        .setDate(WHEN).call();
                assertThat(out).isInstanceOf(MergeOutcome.Conflicted.class);
                var conflicted = (MergeOutcome.Conflicted) out;
                assertThat(conflicted.files()).hasSize(1);
                assertThat(conflicted.files().get(0).path()).as("S13 L-9: large 충돌의 경로는 standin 경로(S09 G-10 의 글 `<경로>` 와 표현이 다름: 정정 후보)").isEqualTo(".hglf/big");
                assertThat(conflicted.files().get(0).kind()).isEqualTo(io.github.search5.hg4j.model.ConflictedFile.Kind.LARGE);
                assertThat(Files.size(dir.resolve(".hg/store/00changelog.i"))).as("병합 개정을 만들지 않는다").isEqualTo(before);
            }
        } finally {
            SafeFiles.deleteTree(copy);
        }
    }
}
