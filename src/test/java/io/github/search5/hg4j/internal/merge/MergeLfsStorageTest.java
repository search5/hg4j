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

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.model.GraftOutcome;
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
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S13 L-3, S09 L-54~L-56: whether a file revision newly created by merge or graft is stored as LFS is decided by the {@code .hglfs} of the result tree and the configuration
 * (not by whether the parents were LFS); objects are placed before the commit is finalized and the {@code lfs} requirement is added. A preview writes neither objects nor requirement. Real hg verify and cat read the result.
 */
class MergeLfsStorageTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);
    private static final String BASE = "1\n2\n3\n4\n5\n6\n7\n8\n";
    private static final String OURS = "1\nO\n3\n4\n5\n6\n7\n8\n";
    private static final String THEIRS = "1\n2\n3\n4\n5\n6\nT\n8\n";
    private static final String MERGED = "1\nO\n3\n4\n5\n6\nT\n8\n";

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static String sha256(String s) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.ISO_8859_1)));
    }

    private static String commit(Hg hg, String parent, String path, String content) throws Exception {
        return hg.commit().setParent(parent == null ? new ParentSpec.Root() : new ParentSpec.Node(NodeId.fromHex(parent))).setUser(USER)
                .setMessage("m " + content.length()).setDate(WHEN)
                .addChange(new FileChange.Put(path, FileContent.of(content.getBytes(StandardCharsets.ISO_8859_1)), null)).call().node().toHex();
    }

    private static Path object(Path dir, String oid) {
        return dir.resolve(".hg/store/lfs/objects").resolve(oid.substring(0, 2)).resolve(oid.substring(2));
    }

    /** Creates two diverged heads while tracking is off, then turns tracking on. */
    private static String[] fork(Path dir, Hg hg) throws Exception {
        String base = commit(hg, null, "t.bin", BASE);
        String ours = commit(hg, base, "t.bin", OURS);
        String theirs = commit(hg, base, "t.bin", THEIRS);
        Files.writeString(dir.resolve(".hg/hgrc"), "[extensions]\nlfs =\n[lfs]\ntrack = **.bin\n");
        return new String[] {base, ours, theirs};
    }

    @Test
    void 병합이_만든_개정은_추적_설정이_맞으면_LFS_로_저장한다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("mlfs");
        try {
            Path dir = work.resolve("r");
            String[] f;
            try (Hg hg = Hg.init().setDirectory(dir).setOptions(options()).call()) {
                f = fork(dir, hg);
            }
            try (Hg hg = Hg.open(dir, options())) { // configuration is taken when the repository is opened, so reopen after turning tracking on
                // a preview writes neither objects nor requirement (L-56)
                var dry = (MergeOutcome.Created) hg.merge().setP1(NodeId.fromHex(f[1])).setP2(NodeId.fromHex(f[2])).setUser(USER)
                        .setMessage("m").setDate(WHEN).setDryRun(true).call();
                assertThat(Files.exists(object(dir, sha256(MERGED)))).isFalse();
                assertThat(Files.readString(dir.resolve(".hg/store/requires"))).doesNotContain("lfs");
                var m = (MergeOutcome.Created) hg.merge().setP1(NodeId.fromHex(f[1])).setP2(NodeId.fromHex(f[2])).setUser(USER)
                        .setMessage("m").setDate(WHEN).call();
                assertThat(m.node()).isEqualTo(dry.node());
                assertThat(Files.readString(object(dir, sha256(MERGED)), StandardCharsets.ISO_8859_1)).isEqualTo(MERGED);
                assertThat(Files.readString(dir.resolve(".hg/store/requires"))).contains("lfs\n");
                Revlog fl = Revlog.open(dir.resolve(".hg/store/data/t.bin.i"), dir.resolve(".hg/store/data/t.bin.d"));
                int last = fl.count() - 1;
                assertThat(fl.flags(last) & Revlog.FLAG_EXTSTORED).isNotZero();
                assertThat(fl.p1(last)).isGreaterThanOrEqualTo(0);
                assertThat(fl.p2(last)).isGreaterThanOrEqualTo(0);
                TestHg.Out v = TestHg.run(dir, "verify", "-q");
                assertThat(v.rc()).as(v.out()).isZero();
                assertThat(TestHg.run(dir, "cat", "-r", m.node().toHex(), "t.bin").out()).isEqualTo(MERGED);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 추적_설정이_맞지_않으면_부모가_LFS_여도_보통_글로_저장한다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("mlfs");
        try {
            Path dir = work.resolve("r");
            String ours;
            String theirs;
            Hg.init().setDirectory(dir).setOptions(options()).call().close();
            Files.writeString(dir.resolve(".hg/hgrc"), "[extensions]\nlfs =\n[lfs]\ntrack = **.bin\n");
            try (Hg hg = Hg.open(dir, options())) {
                String base = commit(hg, null, "t.bin", BASE);
                ours = commit(hg, base, "t.bin", OURS);
                theirs = commit(hg, base, "t.bin", THEIRS);
            }
            Files.writeString(dir.resolve(".hg/hgrc"), "[extensions]\nlfs =\n");
            try (Hg hg = Hg.open(dir, options())) {
                var m = (MergeOutcome.Created) hg.merge().setP1(NodeId.fromHex(ours)).setP2(NodeId.fromHex(theirs)).setUser(USER)
                        .setMessage("m").setDate(WHEN).call();
                Revlog fl = Revlog.open(dir.resolve(".hg/store/data/t.bin.i"), dir.resolve(".hg/store/data/t.bin.d"));
                assertThat(fl.flags(fl.count() - 1)).isZero();
                assertThat(Files.exists(object(dir, sha256(MERGED)))).isFalse();
                TestHg.Out v = TestHg.run(dir, "verify", "-q");
                assertThat(v.rc()).as(v.out()).isZero();
                assertThat(TestHg.run(dir, "cat", "-r", m.node().toHex(), "t.bin").out()).isEqualTo(MERGED);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void graft_가_만든_개정도_LFS_로_저장하고_결과_tree_의_hglfs_를_따른다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("mlfs");
        try {
            Path dir = work.resolve("r");
            String src;
            String dest;
            try (Hg hg = Hg.init().setDirectory(dir).setOptions(options()).call()) {
                String base = commit(hg, null, "t.txt", BASE);
                src = commit(hg, base, "t.txt", THEIRS);
                dest = hg.commit().setParent(new ParentSpec.Node(NodeId.fromHex(base))).setUser(USER).setMessage("dest").setDate(WHEN)
                        .addChange(new FileChange.Put("t.txt", FileContent.of(OURS.getBytes(StandardCharsets.ISO_8859_1)), null))
                        .addChange(new FileChange.Put(".hglfs", FileContent.of("[track]\n**.txt = all()\n".getBytes(StandardCharsets.ISO_8859_1)), null))
                        .call().node().toHex();
            }
            Files.writeString(dir.resolve(".hg/hgrc"), "[extensions]\nlfs =\n");
            try (Hg hg = Hg.open(dir, options())) {
                var g = (GraftOutcome.Applied) hg.graft().setDestination(NodeId.fromHex(dest)).setSources(List.of(NodeId.fromHex(src)))
                        .setUser(USER).setDate(WHEN).call();
                NodeId res = g.steps().get(0).result();
                assertThat(Files.readString(object(dir, sha256(MERGED)), StandardCharsets.ISO_8859_1)).isEqualTo(MERGED);
                assertThat(Files.readString(dir.resolve(".hg/store/requires"))).contains("lfs\n");
                TestHg.Out v = TestHg.run(dir, "verify", "-q");
                assertThat(v.rc()).as(v.out()).isZero();
                assertThat(TestHg.run(dir, "cat", "-r", res.toHex(), "t.txt").out()).isEqualTo(MERGED);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
