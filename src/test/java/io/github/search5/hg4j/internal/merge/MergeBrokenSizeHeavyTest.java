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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.errors.HgException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S13 C-9a: 색인의 크기 칸이 실제 글 길이와 다른 손상 개정(0, -5, +5, 0x7ffffff0)을 병합, 읽기, verify 가 만나도 힙을 그 칸만큼 잡지 않고, 결과는
 * 정상 저장소와 같거나 거절이며 저장소는 바뀌지 않는다. 검열 개정의 크기 칸은 저장 글(삭제 표시)의 길이다. 작은 힙(heavy)에서 돈다.
 */
@Tag("heavy")
class MergeBrokenSizeHeavyTest {
    private static final int[] SIZES = {0, -5, Integer.MIN_VALUE, 0x7ffffff0};

    private static String sh(Path dir, String script) throws Exception {
        String prelude = "export HGRCPATH= HGUSER=t LC_ALL=C.UTF-8\nhg() { (ulimit -v 4000000; command /usr/bin/hg \"$@\"); }\n"
                + "c() { hg commit -A -m \"$1\" -d '0 0' >/dev/null; }\n";
        Process p = new ProcessBuilder("bash", "-c", prelude + script).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor()).as(out).isZero();
        return out.strip();
    }

    /** inline revlog v1 의 {@code rev} 번 항목의 위치. */
    private static int entryAt(byte[] index, int rev) {
        int pos = 0;
        for (int i = 0; i < rev; i++) {
            pos += 64 + ByteBuffer.wrap(index, pos + 8, 4).getInt();
        }
        return pos;
    }

    private static void setSize(Path index, int rev, int size) throws IOException {
        byte[] b = Files.readAllBytes(index);
        ByteBuffer.wrap(b, entryAt(b, rev) + 12, 4).putInt(size);
        Files.write(index, b);
    }

    private static int sizeOf(Path index, int rev) throws IOException {
        byte[] b = Files.readAllBytes(index);
        return ByteBuffer.wrap(b, entryAt(b, rev) + 12, 4).getInt();
    }

    /** 두 쪽이 파일 a 의 다른 줄을 고친 저장소(filelog 개정 0 기준, 1 이쪽, 2 저쪽). */
    private static Path repo(Path work, String name) throws Exception {
        Path r = Files.createDirectories(work.resolve(name));
        sh(r, "hg init .\nfor i in $(seq 0 11); do echo \"line $i\"; done > a; c base\n"
                + "sed -i 's/line 1$/OURS/' a; c ours\nhg up -q 0; sed -i 's/line 9$/THEIRS/' a; c theirs\n");
        return r;
    }

    /** 병합 한 번의 결과: 성공이면 병합 결과의 a, 거절이면 {@code null}. */
    private static byte[] merge(Path r) throws Exception {
        NodeId ours = NodeId.fromHex(sh(r, "hg log -r 1 -T '{node}'"));
        NodeId theirs = NodeId.fromHex(sh(r, "hg log -r 2 -T '{node}'"));
        try (Hg hg = Hg.open(r)) {
            hg.merge().setP1(ours).setP2(theirs).setUser(new HgUser("t <t@x>")).setMessage("m")
                    .setDate(OffsetDateTime.of(1970, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC)).call();
        } catch (HgException e) {
            return null;
        }
        try (Hg hg = Hg.open(r)) {
            NodeId tip = NodeId.fromHex(sh(r, "hg log -r tip -T '{node}'"));
            return hg.cat().setRevision(tip).setPath("a").call();
        }
    }

    @Test
    void 크기_칸이_틀린_개정의_병합은_같은_결과이거나_거절이다() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")));
        Path work = SafeFiles.newTempDir("c9a");
        try {
            byte[] healthy = merge(repo(work, "ok"));
            assertThat(healthy).isNotNull();
            int n = 0;
            for (int rev = 0; rev < 3; rev++) {
                int real = sizeOf(work.resolve("ok/.hg/store/data/a.i"), rev);
                int[] sizes = Arrays.copyOf(SIZES, SIZES.length + 1);
                sizes[SIZES.length] = real + 5;
                for (int size : sizes) {
                    Path r = repo(work, "bad" + n++);
                    Path index = r.resolve(".hg/store/data/a.i");
                    setSize(index, rev, size);
                    byte[] before = Files.readAllBytes(r.resolve(".hg/store/00changelog.i"));
                    byte[] got = merge(r);
                    if (got == null) {
                        assertThat(Files.readAllBytes(r.resolve(".hg/store/00changelog.i"))).as("rev %d size %d 불변", rev, size).isEqualTo(before);
                    } else {
                        assertThat(got).as("rev %d size %d", rev, size).isEqualTo(healthy);
                    }
                    try (Hg hg = Hg.open(r)) {
                        // 음수 중 -1 이 아닌 값도 손상이다: 정상이라고 답하지 않는다
                        assertThat(hg.verify().call().ok()).as("verify rev %d size %d", rev, size).isFalse();
                    }
                }
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 크기_칸이_틀린_개정을_읽으면_내용이_같거나_거절이다() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")));
        Path work = SafeFiles.newTempDir("c9b");
        try {
            Path r = repo(work, "r");
            NodeId ours = NodeId.fromHex(sh(r, "hg log -r 1 -T '{node}'"));
            byte[] healthy;
            try (Hg hg = Hg.open(r)) {
                healthy = hg.cat().setRevision(ours).setPath("a").call();
            }
            Path index = r.resolve(".hg/store/data/a.i");
            for (int size : SIZES) {
                setSize(index, 1, size);
                try (Hg hg = Hg.open(r)) {
                    byte[] got = hg.cat().setRevision(ours).setPath("a").call();
                    assertThat(got).as("size %d", size).isEqualTo(healthy);
                } catch (HgException expected) {
                    assertThat(expected.getMessage()).as("size %d", size).isNotBlank();
                }
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /**
     * 복사 기록이 든 개정의 크기 칸이 틀려도 복사 기록을 못 본 채 다른 결과를 쓰지 않는다. 이쪽이 {@code a} 를 {@code b} 로
     * 옮기고 저쪽이 {@code a} 를 고친 병합은 정상 결과(수정이 {@code b} 에)이거나 거절이다.
     */
    @Test
    void 크기_칸이_틀린_복사_기록_개정의_병합은_같은_결과이거나_거절이다() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")));
        Path work = SafeFiles.newTempDir("c9d");
        try {
            Path ok = renamed(work, "ok");
            String healthy = mergeRenamed(ok);
            assertThat(healthy).contains("THEIRS").doesNotContain("a\n=");
            int n = 0;
            int real = sizeOf(work.resolve("ok/.hg/store/data/b.i"), 0);
            for (int size : new int[] {0, 1, 2, 3, -5, Integer.MIN_VALUE, 0x7ffffff0, real - 5, real + 5}) {
                Path r = renamed(work, "bad" + n++);
                setSize(r.resolve(".hg/store/data/b.i"), 0, size);
                byte[] before = Files.readAllBytes(r.resolve(".hg/store/00changelog.i"));
                String got = mergeRenamed(r);
                if (got.startsWith("refused")) {
                    assertThat(Files.readAllBytes(r.resolve(".hg/store/00changelog.i"))).as("size %d 불변", size).isEqualTo(before);
                } else {
                    assertThat(got).as("size %d", size).isEqualTo(healthy);
                }
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static Path renamed(Path work, String name) throws Exception {
        Path r = Files.createDirectories(work.resolve(name));
        sh(r, "hg init .\nfor i in $(seq 0 11); do echo \"line $i\"; done > a; c base\n"
                + "hg mv a b; c ours\nhg up -q 0; sed -i 's/line 9$/THEIRS/' a; c theirs\n");
        return r;
    }

    /** 병합 결과의 파일마다 이름과 글, 병합하지 못하면 {@code refused} 로 시작하는 설명. */
    private static String mergeRenamed(Path r) throws Exception {
        NodeId ours = NodeId.fromHex(sh(r, "hg log -r 1 -T '{node}'"));
        NodeId theirs = NodeId.fromHex(sh(r, "hg log -r 2 -T '{node}'"));
        try (Hg hg = Hg.open(r)) {
            var out = hg.merge().setP1(ours).setP2(theirs).setUser(new HgUser("t <t@x>")).setMessage("m")
                    .setDate(OffsetDateTime.of(1970, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC)).call();
            if (!(out instanceof io.github.search5.hg4j.model.MergeOutcome.Created c)) {
                return "conflict " + out;
            }
            StringBuilder sb = new StringBuilder();
            for (String f : sh(r, "hg files -r " + c.node().toHex()).split("\n")) {
                sb.append(f).append("\n=").append(new String(hg.cat().setRevision(c.node()).setPath(f).call(), StandardCharsets.UTF_8));
            }
            return sb.toString();
        } catch (HgException e) {
            return "refused " + e.getMessage();
        }
    }

    /** 검열 개정이 낀 병합은 거절되고 저장소는 그대로이며 힙을 크게 잡지 않는다. 크기 칸은 삭제 표시의 길이다. */
    @Test
    void 검열_개정이_낀_병합() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")));
        Path work = SafeFiles.newTempDir("c9c");
        try {
            Path r = repo(work, "r");
            // 검열은 head 의 파일 개정을 받지 않으므로 이쪽 위에 커밋 하나를 더한 뒤 이쪽 개정(filelog 1)을 검열한다
            sh(r, "hg up -q -C 1; echo tail >> a; c later; hg up -q -C null; hg --config extensions.censor= censor -r 1 a >/dev/null");
            Path index = r.resolve(".hg/store/data/a.i");
            byte[] b = Files.readAllBytes(index);
            int at = entryAt(b, 1);
            assertThat(ByteBuffer.wrap(b, at + 6, 2).getShort() & 0xffff).isEqualTo(0x8000);
            assertThat(sizeOf(index, 1)).isLessThan(100);
            byte[] before = Files.readAllBytes(r.resolve(".hg/store/00changelog.i"));
            assertThat(merge(r)).as("검열 개정이 낀 병합은 거절").isNull();
            assertThat(Files.readAllBytes(r.resolve(".hg/store/00changelog.i"))).isEqualTo(before);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
