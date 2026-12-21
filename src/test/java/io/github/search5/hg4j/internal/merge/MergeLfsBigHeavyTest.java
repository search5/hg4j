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
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * A 128 MiB LFS revision newly written by merge or graft is placed into the object directory under {@code -Xmx256m}
 * (the content is streamed instead of being read through a growing array, so the heap never holds two copies of one file).
 */
class MergeLfsBigHeavyTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);
    private static final long SIZE = MergeBigBinaryHeavyTest.SIZE;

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

    private static Path newRepo(Path work) throws Exception {
        Path dir = work.resolve("r");
        Hg.init().setDirectory(dir).setOptions(options()).call().close();
        Files.writeString(dir.resolve(".hg/hgrc"), "[extensions]\nlfs =\n[lfs]\ntrack = **.bin\n");
        return dir;
    }

    /** Merging a 128 MiB LFS file whose histories differ but whose contents are equal writes a new LFS revision with two parents. */
    @Test
    @Tag("heavy")
    void 병합이_쓰는_128MiB_LFS_개정은_힙에_두_벌_올리지_않는다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("mlfsbig");
        String node;
        try {
            Path dir = newRepo(work);
            try (Hg hg = Hg.open(dir, options())) {
                String base = commit(hg, new ParentSpec.Root(), "base", "big.bin", MergeBigBinaryHeavyTest.binary(SIZE, 1));
                String o1 = commit(hg, at(base), "o1", "big.bin", MergeBigBinaryHeavyTest.binary(SIZE, 2));
                String ours = commit(hg, at(o1), "ours", "big.bin", MergeBigBinaryHeavyTest.binary(SIZE, 3));
                String theirs = commit(hg, at(base), "theirs", "big.bin", MergeBigBinaryHeavyTest.binary(SIZE, 3));
                MergeOutcome run = hg.merge().setP1(NodeId.fromHex(ours)).setP2(NodeId.fromHex(theirs)).setUser(USER).setMessage("m")
                        .setDate(WHEN).call();
                node = ((MergeOutcome.Created) run).node().toHex();
            }
            assertThat(MergePublicApiTest.hg(dir, "verify", "-q")).endsWith("#0");
            assertThat(MergeBigChainHeavyTest.hgCatSha(dir, node, "big.bin"))
                    .isEqualTo(MergeBigChainHeavyTest.sha256(MergeBigBinaryHeavyTest.binary(SIZE, 3)));
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** Grafting a changeset that changed a 128 MiB LFS file writes a new LFS revision (its parent differs). */
    @Test
    @Tag("heavy")
    void graft_가_옮기는_128MiB_LFS_개정은_힙에_두_벌_올리지_않는다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("mlfsbig");
        String tip;
        try {
            Path dir = newRepo(work);
            try (Hg hg = Hg.open(dir, options())) {
                String base = commit(hg, new ParentSpec.Root(), "base", "big.bin", MergeBigBinaryHeavyTest.binary(SIZE, 1));
                String dest = commit(hg, at(base), "dest", "small.txt", FileContent.of("x\n".getBytes()));
                String src = commit(hg, at(base), "src", "big.bin", MergeBigBinaryHeavyTest.binary(SIZE, 2));
                GraftOutcome run = hg.graft().setDestination(NodeId.fromHex(dest)).setSources(List.of(NodeId.fromHex(src))).call();
                tip = ((GraftOutcome.Applied) run).steps().get(0).result().toHex();
            }
            assertThat(MergePublicApiTest.hg(dir, "verify", "-q")).endsWith("#0");
            assertThat(MergeBigChainHeavyTest.hgCatSha(dir, tip, "big.bin"))
                    .isEqualTo(MergeBigChainHeavyTest.sha256(MergeBigBinaryHeavyTest.binary(SIZE, 2)));
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /**
     * Line-level merge of an LFS file whose two sides changed different lines. The default size is 20 MiB under {@code -Xmx256m}; another size comes from the environment variable
     * {@code LFS_LINE_MIB} (for measuring the minimum heap, combine it with {@code -Pheavy.xmx}).
     */
    @Test
    @Tag("heavy")
    void LFS_글의_줄_병합() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        long bytes = Long.parseLong(System.getenv().getOrDefault("LFS_LINE_MIB", "20")) << 20;
        long last = bytes / 64 - 1;
        // the content is generated as a stream so the test itself stays off the heap: 64-byte lines; ours changes the first line, theirs changes the last
        Path work = SafeFiles.newTempDir("mlfsline");
        try {
            Path dir = newRepo(work);
            String node;
            try (Hg hg = Hg.open(dir, options())) {
                String base = commit(hg, new ParentSpec.Root(), "base", "big.bin", MergeBigChainHeavyTest.changed(bytes, 64, l -> false));
                String ours = commit(hg, at(base), "ours", "big.bin", MergeBigChainHeavyTest.changed(bytes, 64, l -> l == 0));
                String theirs = commit(hg, at(base), "theirs", "big.bin", MergeBigChainHeavyTest.changed(bytes, 64, l -> l == last));
                MergeOutcome run = hg.merge().setP1(NodeId.fromHex(ours)).setP2(NodeId.fromHex(theirs)).setUser(USER).setMessage("m")
                        .setDate(WHEN).call();
                node = ((MergeOutcome.Created) run).node().toHex();
            }
            assertThat(MergePublicApiTest.hg(dir, "verify", "-q")).endsWith("#0");
            assertThat(MergeBigChainHeavyTest.hgCatSha(dir, node, "big.bin")).isEqualTo(MergeBigChainHeavyTest.sha256(MergeBigChainHeavyTest.changed(bytes, 64, l -> l == 0 || l == last)));
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
