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

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.model.MergeOutcome;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S13 M-5, M-6, M-2: a merge involving big files (limit 128 MiB) passes under -Xmx256m without reading the content, or is rejected as toolarge by size alone; when three texts have to be line-merged the heap falls short and it is rejected with {@code RESOURCE}. */
class MergeHeavyTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    /** The guaranteed size of one line merge input text (M-5): 128 MiB. */
    private static final long LIMIT = 128L << 20;

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    /** Content streamed out with 64-byte lines for {@code size} bytes. The variant number changes the first character of the first line. */
    private static FileContent generated(long size, int variant) {
        return generated(size, variant, false);
    }

    /** When {@code nul} is true the first byte is NUL, so the content skips the line merge and becomes a binary conflict. */
    private static FileContent generated(long size, int variant, boolean nul) {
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
                    long col = p & 63;
                    buf[off + i] = col == 63 ? (byte) '\n' : p == 0 ? (nul ? (byte) 0 : (byte) ('A' + variant)) : (byte) ('a' + (int) ((p >> 6) % 26));
                }
                done += n;
                return n;
            }
        };
    }

    private static String commit(Hg hg, ParentSpec parent, String msg, FileChange... changes) throws Exception {
        var c = hg.commit().setParent(parent).setUser(USER).setMessage(msg).setDate(WHEN);
        for (FileChange ch : changes) {
            c.addChange(ch);
        }
        return c.call().node().toHex();
    }

    /** A big file changed on one side only is taken without reading the content: 300 MiB, -Xmx256m, preview and execution agree, and a real hg verify is clean. */
    @Test
    @Tag("heavy")
    void 한쪽만_바꾼_큰_파일은_읽지_않고_통과한다() throws Exception {
        Path work = SafeFiles.newTempDir("mh");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options()).call()) {
            String base = commit(hg, new ParentSpec.Root(), "base", new FileChange.Put("big.bin", generated(300L << 20, 0), null),
                    new FileChange.Put("a", FileContent.of("a\n".getBytes()), null));
            String ours = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "ours", new FileChange.Put("a", FileContent.of("a1\n".getBytes()), null));
            String theirs = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "theirs", new FileChange.Put("big.bin", generated(300L << 20, 1), null));
            var q = hg.merge().setP1(NodeId.fromHex(ours)).setP2(NodeId.fromHex(theirs)).setUser(USER).setMessage("m").setDate(WHEN);
            MergeOutcome dry = q.setDryRun(true).call();
            MergeOutcome run = hg.merge().setP1(NodeId.fromHex(ours)).setP2(NodeId.fromHex(theirs)).setUser(USER).setMessage("m").setDate(WHEN).call();
            assertThat(((MergeOutcome.Created) run).node()).isEqualTo(((MergeOutcome.Created) dry).node());
            var tr = hg.treeMerge().setOurs(NodeId.fromHex(ours)).setTheirs(NodeId.fromHex(theirs)).call();
            assertThat(tr.conflicts()).isEmpty();
            assertThat(tr.additions()).hasSize(1);
        }
        var v = MergePublicApiTest.hg(work.resolve("r"), "verify", "-q");
        assertThat(v).endsWith("#0");
        SafeFiles.deleteTree(work);
    }

    /** A text over 128 MiB changed on both sides is rejected as toolarge by size before reading the content, the repository is unchanged, and the preview agrees (M-5, P-11). */
    @Test
    @Tag("heavy")
    void 양쪽이_바꾼_128MiB_더하기_1바이트_글은_toolarge_로_거절한다() throws Exception {
        Path work = SafeFiles.newTempDir("mh");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options()).call()) {
            long size = LIMIT + 1;
            String base = commit(hg, new ParentSpec.Root(), "base", new FileChange.Put("big.txt", generated(size, 0), null));
            String ours = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "ours", new FileChange.Put("big.txt", generated(size, 1), null));
            String theirs = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "theirs", new FileChange.Put("big.txt", generated(size, 2), null));
            String before = MergePublicApiTest.snapshot(work.resolve("r"));
            for (boolean dry : new boolean[] {true, false}) {
                assertThatThrownBy(() -> hg.merge().setP1(NodeId.fromHex(ours)).setP2(NodeId.fromHex(theirs)).setUser(USER).setMessage("m")
                        .setDate(WHEN).setDryRun(dry).call()).isInstanceOfSatisfying(HgLimitException.class,
                                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.TOO_LARGE));
            }
            assertThat(MergePublicApiTest.snapshot(work.resolve("r"))).isEqualTo(before);
        }
        SafeFiles.deleteTree(work);
    }

    /**
     * M-5a: when three texts within the guaranteed size (128 MiB; 100 MiB each) changed on both sides must be line-merged, the heap really falls short under -Xmx256m
     * (heavyTest in build.gradle.kts; the line merge loads the three texts as byte arrays, so three 100 MiB texts alone are 300 MiB and exceed the 256 MiB heap). Then no {@code OutOfMemoryError}
     * reaches the application: it is rejected with {@code RESOURCE}, the repository stays as it was, and a small merge still works in the same JVM (V20).
     */
    @Test
    @Tag("heavy")
    void 보장_크기_안의_큰_병합이_힙이_모자라면_resource_거절이고_JVM과_저장소는_산다() throws Exception {
        Path work = SafeFiles.newTempDir("mh");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options()).call()) {
            long size = 100L << 20;
            String base = commit(hg, new ParentSpec.Root(), "base", new FileChange.Put("big.txt", generated(size, 0), null),
                    new FileChange.Put("a", FileContent.of("a\n".getBytes()), null));
            String ours = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "ours", new FileChange.Put("big.txt", generated(size, 1), null));
            String theirs = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "theirs", new FileChange.Put("big.txt", generated(size, 2), null));
            String before = MergePublicApiTest.snapshot(work.resolve("r"));
            assertThatThrownBy(() -> hg.merge().setP1(NodeId.fromHex(ours)).setP2(NodeId.fromHex(theirs)).setUser(USER).setMessage("m").setDate(WHEN)
                    .call()).isInstanceOfSatisfying(HgLimitException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.RESOURCE));
            assertThat(MergePublicApiTest.snapshot(work.resolve("r"))).isEqualTo(before);
            // a small merge still works in the same JVM
            String o2 = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "o2", new FileChange.Put("a", FileContent.of("a1\n".getBytes()), null));
            String t2 = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "t2", new FileChange.Put("c", FileContent.of("c\n".getBytes()), null));
            assertThat(hg.merge().setP1(NodeId.fromHex(o2)).setP2(NodeId.fromHex(t2)).setUser(USER).setMessage("m2").setDate(WHEN).call())
                    .isInstanceOf(MergeOutcome.Created.class);
        }
        assertThat(MergePublicApiTest.hg(work.resolve("r"), "verify", "-q")).endsWith("#0");
        SafeFiles.deleteTree(work);
    }

    /** Even when only the base text, one of the three, exceeds 128 MiB by 1 byte it is toolarge (the largest one counts, they are not summed), and the repository is unchanged. The other two are small. */
    @Test
    @Tag("heavy")
    void 기준_글_하나만_128MiB_더하기_1바이트여도_toolarge_로_거절한다() throws Exception {
        Path work = SafeFiles.newTempDir("mh");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options()).call()) {
            String base = commit(hg, new ParentSpec.Root(), "base", new FileChange.Put("big.bin", generated(LIMIT + 1, 0, true), null));
            String ours = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "ours", new FileChange.Put("big.bin", FileContent.of("one\n".getBytes()), null));
            String theirs = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "theirs", new FileChange.Put("big.bin", FileContent.of("two\n".getBytes()), null));
            String before = MergePublicApiTest.snapshot(work.resolve("r"));
            for (boolean dry : new boolean[] {true, false}) {
                assertThatThrownBy(() -> hg.merge().setP1(NodeId.fromHex(ours)).setP2(NodeId.fromHex(theirs)).setUser(USER).setMessage("m")
                        .setDate(WHEN).setDryRun(dry).call()).isInstanceOfSatisfying(HgLimitException.class,
                                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.TOO_LARGE));
            }
            assertThatThrownBy(() -> hg.treeMerge().setOurs(NodeId.fromHex(ours)).setTheirs(NodeId.fromHex(theirs)).call())
                    .isInstanceOfSatisfying(HgLimitException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.TOO_LARGE));
            assertThat(MergePublicApiTest.snapshot(work.resolve("r"))).isEqualTo(before);
        }
        SafeFiles.deleteTree(work);
    }
}
