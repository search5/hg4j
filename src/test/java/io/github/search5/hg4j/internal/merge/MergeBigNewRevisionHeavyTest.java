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
import io.github.search5.hg4j.model.GraftOutcome;
import io.github.search5.hg4j.model.MergeOutcome;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S13 M-6: squash and graft write new revisions of a 300 MiB file, larger than the heap ({@code -Xmx256m}). The parents differ,
 * so a new filelog revision is needed, but its content is the source revision unchanged and nothing has to be decided by
 * reading (M-5 (e)). Being over 128 MiB, it is an input that would be rejected with {@code RESOURCE} if loaded on the heap. The
 * content is hashed and written as a stream from the source revision (no temporary file, M-10); the result passes a real hg
 * {@code verify} cleanly and the SHA-256 of the content equals the source's. An LFS repository streams the content into the object folder.
 */
class MergeBigNewRevisionHeavyTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);
    private static final long SIZE = 300L << 20;

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static String commit(Hg hg, ParentSpec parent, String msg, String path, FileContent c) throws Exception {
        return hg.commit().setParent(parent).setUser(USER).setMessage(msg).setDate(WHEN).addChange(new FileChange.Put(path, c, null)).call()
                .node().toHex();
    }

    private static ParentSpec at(String n) {
        return new ParentSpec.Node(NodeId.fromHex(n));
    }

    private record Scene(Path dir, String dest, String src, String src2) {}

    private static Scene scene(Path work, boolean lfs) throws Exception {
        Path dir = work.resolve("r");
        Hg.init().setDirectory(dir).setOptions(options()).call().close();
        if (lfs) {
            Files.writeString(dir.resolve(".hg/hgrc"), "[extensions]\nlfs =\n[lfs]\ntrack = **.bin\n");
        }
        try (Hg hg = Hg.open(dir, options())) {
            String base = commit(hg, new ParentSpec.Root(), "base", "big.bin", MergeBigBinaryHeavyTest.binary(SIZE, 1));
            String dest = commit(hg, at(base), "dest", "small.txt", FileContent.of("x\n".getBytes()));
            String src = commit(hg, at(base), "src", "big.bin", MergeBigBinaryHeavyTest.binary(SIZE, 2));
            String src2 = commit(hg, at(src), "src2", "big.bin", MergeBigBinaryHeavyTest.binary(SIZE, 3));
            return new Scene(dir, dest, src, src2);
        }
    }

    private static void check(Path dir, String node, int variant) throws Exception {
        assertThat(MergePublicApiTest.hg(dir, "verify", "-q")).endsWith("#0");
        assertThat(MergeBigChainHeavyTest.hgCatSha(dir, node, "big.bin")).isEqualTo(MergeBigChainHeavyTest.sha256(MergeBigBinaryHeavyTest.binary(SIZE, variant)));
    }

    private void graftAndSquash(boolean lfs) throws Exception {
        Path work = SafeFiles.newTempDir("mbnr");
        try {
            Scene s = scene(work, lfs);
            NodeId dest = NodeId.fromHex(s.dest());
            String tip;
            try (Hg hg = Hg.open(s.dir(), options())) {
                GraftOutcome dry = hg.graft().setDestination(dest).setSources(List.of(NodeId.fromHex(s.src()), NodeId.fromHex(s.src2())))
                        .setUser(USER).setDate(WHEN).setDryRun(true).call();
                GraftOutcome run = hg.graft().setDestination(dest).setSources(List.of(NodeId.fromHex(s.src()), NodeId.fromHex(s.src2())))
                        .setUser(USER).setDate(WHEN).call();
                var steps = ((GraftOutcome.Applied) run).steps();
                assertThat(steps).hasSize(2);
                assertThat(steps.get(1).result()).isEqualTo(((GraftOutcome.Applied) dry).steps().get(1).result());
                tip = steps.get(1).result().toHex();
                MergeOutcome sq = hg.squash().setP1(dest).setP2(NodeId.fromHex(s.src2())).setUser(USER).setMessage("sq").setDate(WHEN).call();
                assertThat(sq).isInstanceOf(MergeOutcome.Created.class);
                check(s.dir(), ((MergeOutcome.Created) sq).node().toHex(), 3);
            }
            if (!lfs) {
                check(s.dir(), tip, 3);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    @Tag("heavy")
    void 힙보다_큰_파일의_graft_와_squash_새_개정은_힙에_올리지_않고_쓴다() throws Exception {
        graftAndSquash(false);
    }

    @Test
    @Tag("heavy")
    void LFS_저장소에서도_힙보다_큰_파일의_새_개정은_객체_폴더로_흘려_놓는다() throws Exception {
        graftAndSquash(true);
    }
}
