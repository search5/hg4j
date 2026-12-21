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
 * S13 C-9a: when a merge, a read or verify meets a damaged revision whose index size field differs from the real text length
 * (0, -5, +5, 0x7ffffff0), the heap is not reserved according to that field; the result equals that of a healthy repository or is
 * a rejection, and the repository does not change. The size field of a censored revision is the length of the stored text (the deletion marker). Runs on a small heap (heavy).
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

    /** The position of entry number {@code rev} in an inline revlog v1. */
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

    /** A repository where the two sides edit different lines of file a (filelog revision 0 is the base, 1 is ours, 2 is theirs). */
    private static Path repo(Path work, String name) throws Exception {
        Path r = Files.createDirectories(work.resolve(name));
        sh(r, "hg init .\nfor i in $(seq 0 11); do echo \"line $i\"; done > a; c base\n"
                + "sed -i 's/line 1$/OURS/' a; c ours\nhg up -q 0; sed -i 's/line 9$/THEIRS/' a; c theirs\n");
        return r;
    }

    /** The result of one merge: the merged a on success, {@code null} on rejection. */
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
                        // a negative value other than -1 is damage too: it must not be answered as healthy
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
     * Even when the size field of a revision that carries a copy record is wrong, a result that overlooks the copy record is not
     * written. A merge in which ours moves {@code a} to {@code b} and theirs edits {@code a} gives the normal result (the edit
     * lands in {@code b}) or a rejection.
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

    /** For each file of the merge result, its name and text, or a description starting with {@code refused} when the merge could not be done. */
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

    /** A merge involving a censored revision is rejected, the repository stays as it was, and no large heap is reserved. The size field is the length of the deletion marker. */
    @Test
    void 검열_개정이_낀_병합() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")));
        Path work = SafeFiles.newTempDir("c9c");
        try {
            Path r = repo(work, "r");
            // censor does not accept a file revision on a head, so add one more commit on top of ours and then censor ours (filelog 1)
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
