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

/** S13 M-5, M-6, M-2: 큰 파일이 낀 병합(한도 128 MiB)이 -Xmx256m 에서 내용을 읽지 않고 통과하거나 크기만 보고 toolarge 로 거절하며, 세 글을 줄 병합해야 하면 힙이 모자라 {@code RESOURCE} 로 거절된다. */
class MergeHeavyTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    /** 줄 병합 입력 글 하나의 보장 크기(M-5): 128 MiB. */
    private static final long LIMIT = 128L << 20;

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    /** 64바이트 줄로 {@code size} 바이트를 흘려 내는 내용. 변형 번호가 첫 줄의 첫 글자를 바꾼다. */
    private static FileContent generated(long size, int variant) {
        return generated(size, variant, false);
    }

    /** {@code nul} 이면 첫 바이트가 NUL 이어서 줄 병합을 하지 않고 이진 충돌이 되는 내용. */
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

    /** 한쪽만 바꾼 큰 파일은 내용을 읽지 않고 가져온다: 300 MiB, -Xmx256m, 미리 보기와 실행이 같고 실제 hg verify 가 깨끗하다. */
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

    /** 양쪽이 바꾼 128 MiB 를 넘는 글은 내용을 읽기 전에 크기로 toolarge, 저장소 불변, 미리 보기도 같다(M-5, P-11). */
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
     * M-5a: 보장 크기(128 MiB) 안의 세 글(각 100 MiB)을 양쪽이 바꿔 줄 병합해야 하면 -Xmx256m(build.gradle.kts 의 heavyTest) 에서 힙이 실제로 모자라고(줄 병합은 세 글을 바이트 배열로 올리므로 100 MiB 글 셋만 300 MiB 라 256 MiB 힙을 넘는다), 이때 {@code OutOfMemoryError} 가 응용에 나가지 않고 {@code RESOURCE} 로 거절되며 저장소는 그대로이고 같은 JVM 에서 작은
     * 병합이 이어서 된다(V20).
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
            // 같은 JVM 에서 작은 병합은 이어서 된다
            String o2 = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "o2", new FileChange.Put("a", FileContent.of("a1\n".getBytes()), null));
            String t2 = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "t2", new FileChange.Put("c", FileContent.of("c\n".getBytes()), null));
            assertThat(hg.merge().setP1(NodeId.fromHex(o2)).setP2(NodeId.fromHex(t2)).setUser(USER).setMessage("m2").setDate(WHEN).call())
                    .isInstanceOf(MergeOutcome.Created.class);
        }
        assertThat(MergePublicApiTest.hg(work.resolve("r"), "verify", "-q")).endsWith("#0");
        SafeFiles.deleteTree(work);
    }

    /** 세 글 가운데 기준 글 하나만 128 MiB 를 1바이트 넘어도 toolarge 이고(합산하지 않고 가장 큰 것 하나), 저장소는 불변이다. 나머지 둘은 작다. */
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
