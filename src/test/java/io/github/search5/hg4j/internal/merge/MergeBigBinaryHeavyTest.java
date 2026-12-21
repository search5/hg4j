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
import io.github.search5.hg4j.model.ConflictedFile;
import io.github.search5.hg4j.model.GraftOutcome;
import io.github.search5.hg4j.model.MergeOutcome;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S13 M-6, 17.3 {@code big-binary}: merging a binary file of the guaranteed size (128 MiB) decides the result under -Xmx256m
 * without collecting the content on the heap. Cases: only one side changed, both sides differ (binary conflict), both sides have
 * different histories but the same content (a new revision), and a big file moved by graft (which writes a new revision).
 */
class MergeBigBinaryHeavyTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);
    static final long SIZE = 128L << 20;

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    /** Binary text whose first byte is NUL. A variant changes only the 100th byte. */
    static FileContent binary(long size, int variant) {
        return () -> new InputStream() {
            long done;

            @Override
            public int read() {
                byte[] b = new byte[1];
                return read(b, 0, 1) < 0 ? -1 : b[0] & 0xff;
            }

            @Override
            public int read(byte[] buf, int off, int len) {
                if (done >= size) {
                    return -1;
                }
                int n = (int) Math.min(len, size - done);
                for (int i = 0; i < n; i++) {
                    long p = done + i;
                    buf[off + i] = p == 0 ? 0 : p == 100 ? (byte) variant : (byte) ((p * 31 + (p >> 12)) & 0x7f | 1);
                }
                done += n;
                return n;
            }
        };
    }

    private static String commit(Hg hg, ParentSpec parent, String msg, String path, FileContent c) throws Exception {
        return hg.commit().setParent(parent).setUser(USER).setMessage(msg).setDate(WHEN).addChange(new FileChange.Put(path, c, null)).call().node().toHex();
    }

    private static ParentSpec at(String n) {
        return new ParentSpec.Node(NodeId.fromHex(n));
    }

    @Test
    @Tag("heavy")
    void 양쪽이_다르게_바꾼_128MiB_이진은_힙에_모으지_않고_이진_충돌이다() throws Exception {
        Path work = SafeFiles.newTempDir("mbb");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options()).call()) {
            String base = commit(hg, new ParentSpec.Root(), "base", "big.bin", binary(SIZE, 1));
            String ours = commit(hg, at(base), "ours", "big.bin", binary(SIZE, 2));
            String theirs = commit(hg, at(base), "theirs", "big.bin", binary(SIZE, 3));
            for (boolean dry : new boolean[] {true, false}) {
                MergeOutcome out = hg.merge().setP1(NodeId.fromHex(ours)).setP2(NodeId.fromHex(theirs)).setUser(USER).setMessage("m").setDate(WHEN)
                        .setDryRun(dry).call();
                assertThat(out).isInstanceOf(MergeOutcome.Conflicted.class);
                MergeOutcome.Conflicted c = (MergeOutcome.Conflicted) out;
                assertThat(c.files()).extracting(ConflictedFile::path).containsExactly("big.bin");
                assertThat(c.files().get(0).kind()).isEqualTo(ConflictedFile.Kind.BINARY);
            }
            var tr = hg.treeMerge().setOurs(NodeId.fromHex(ours)).setTheirs(NodeId.fromHex(theirs)).call();
            assertThat(tr.conflicts()).hasSize(1);
        }
        SafeFiles.deleteTree(work);
    }

    /** When both sides have different histories but the same content (the same-content decision of M-6), there is no conflict and a new file revision with two parents results. Neither the decision nor the storing collects the 128 MiB on the heap. */
    @Test
    @Tag("heavy")
    void 이력은_달라도_내용이_같은_128MiB_이진은_힙에_모으지_않고_새_개정으로_병합한다() throws Exception {
        Path work = SafeFiles.newTempDir("mbb");
        String node;
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options()).call()) {
            String base = commit(hg, new ParentSpec.Root(), "base", "big.bin", binary(SIZE, 1));
            String o1 = commit(hg, at(base), "o1", "big.bin", binary(SIZE, 2));
            String ours = commit(hg, at(o1), "ours", "big.bin", binary(SIZE, 3));
            String theirs = commit(hg, at(base), "theirs", "big.bin", binary(SIZE, 3));
            MergeOutcome dry = hg.merge().setP1(NodeId.fromHex(ours)).setP2(NodeId.fromHex(theirs)).setUser(USER).setMessage("m").setDate(WHEN)
                    .setDryRun(true).call();
            MergeOutcome run = hg.merge().setP1(NodeId.fromHex(ours)).setP2(NodeId.fromHex(theirs)).setUser(USER).setMessage("m").setDate(WHEN).call();
            node = ((MergeOutcome.Created) run).node().toHex();
            assertThat(node).isEqualTo(((MergeOutcome.Created) dry).node().toHex());
        }
        assertThat(MergePublicApiTest.hg(work.resolve("r"), "verify", "-q")).endsWith("#0");
        assertThat(MergeBigChainHeavyTest.hgCatSha(work.resolve("r"), node, "big.bin")).isEqualTo(MergeBigChainHeavyTest.sha256(binary(SIZE, 3)));
        SafeFiles.deleteTree(work);
    }

    /** Grafting a changeset that changed a 128 MiB binary file on one side only writes a new file revision (the parents differ). The content is streamed out without being loaded on the heap. */
    @Test
    @Tag("heavy")
    void graft_가_옮기는_128MiB_이진_개정은_힙에_모으지_않고_쓴다() throws Exception {
        Path work = SafeFiles.newTempDir("mbb");
        String tip;
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options()).call()) {
            String base = commit(hg, new ParentSpec.Root(), "base", "big.bin", binary(SIZE, 1));
            String dest = commit(hg, at(base), "dest", "small.txt", FileContent.of("x\n".getBytes()));
            String src = commit(hg, at(base), "src", "big.bin", binary(SIZE, 2));
            GraftOutcome dry = hg.graft().setDestination(NodeId.fromHex(dest)).setSources(List.of(NodeId.fromHex(src))).setDryRun(true).call();
            GraftOutcome run = hg.graft().setDestination(NodeId.fromHex(dest)).setSources(List.of(NodeId.fromHex(src))).call();
            tip = ((GraftOutcome.Applied) run).steps().get(0).result().toHex();
            assertThat(tip).isEqualTo(((GraftOutcome.Applied) dry).steps().get(0).result().toHex());
        }
        assertThat(MergePublicApiTest.hg(work.resolve("r"), "verify", "-q")).endsWith("#0");
        assertThat(MergeBigChainHeavyTest.hgCatSha(work.resolve("r"), tip, "big.bin")).isEqualTo(MergeBigChainHeavyTest.sha256(binary(SIZE, 2)));
        SafeFiles.deleteTree(work);
    }
}
