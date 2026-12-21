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
 * S13 M-6: 힙({@code -Xmx256m})보다 큰 300 MiB 파일의 새 개정을 squash, graft 가 쓴다(부모가 달라 새 filelog 개정이 필요하지만 내용은
 * 원본 개정 그대로이고 읽어서 정할 것이 없다: M-5 (e)). 128 MiB 를 넘는 글이라 힙에 올리면 {@code RESOURCE} 로 거절되던 입력이다. 내용을 원본
 * 개정에서 흘려 해시하고 흘려 쓰며(임시 파일 없음, M-10), 결과는 실제 hg {@code verify} 가 깨끗하고 내용의 SHA-256 이 원본과 같다. LFS 저장소는
 * 객체 폴더로 흘려 놓는다.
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
