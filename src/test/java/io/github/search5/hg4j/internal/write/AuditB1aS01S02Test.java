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
package io.github.search5.hg4j.internal.write;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.format.ChangesetCodec;
import io.github.search5.hg4j.internal.format.ManifestCodec;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.RepoState;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.store.RequirementsFile;
import io.github.search5.hg4j.internal.txn.Transaction;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** Discrepancies found in the exhaustive cross-check of specifications S01 and S02 (B1a). */
class AuditB1aS01S02Test {
    private static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static HgEnvironment env() {
        return HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build();
    }

    private static RepoState state(Path root) throws IOException {
        return RepoState.of(OpenRepo.open(root, env()));
    }

    @Test
    void F20_표시_글은_두_자리_16진수다() throws Exception {
        Path d = SafeFiles.newTempDir("b1a-f20");
        try {
            Path i = d.resolve("x.i");
            Files.write(i, new byte[] {0, 1, 0, 0});
            assertThatThrownBy(() -> Revlog.open(i, d.resolve("x.d"))).hasMessage("unknown flags (0x01) in version 0 revlog x.i");
            Files.write(i, new byte[] {0, 3, (byte) 0xde, (byte) 0xad});
            assertThatThrownBy(() -> Revlog.open(i, d.resolve("x.d"))).hasMessage("unknown flags (0x03) in version 57005 revlog x.i");
        } finally {
            SafeFiles.deleteTree(d);
        }
    }

    @Test
    void F31_V13_manifest_글의_모양_오류는_읽기에서_거절한다() {
        String n = "a".repeat(40);
        assertThat(parses("a\0" + n + "\nb\0" + n + "x\n")).isTrue();
        assertThat(parses("b\0" + n + "\na\0" + n + "\n")).as("unsorted").isFalse();
        assertThat(parses("a\0" + n + "\na\0" + n + "\n")).as("duplicate").isFalse();
        assertThat(parses("a\0" + n + "q\n")).as("bad flag").isFalse();
        assertThat(parses("a\0" + n + "xl\n")).as("two flags").isFalse();
        assertThat(parses("a\0" + "g".repeat(40) + "\n")).as("bad hex").isFalse();
        assertThat(parses("a\0" + n)).as("no newline").isFalse();
        assertThat(parses("a\0abc\n")).as("short").isFalse();
        assertThat(parses("abc\n")).as("no nul").isFalse();
    }

    private static boolean parses(String text) {
        try {
            ManifestCodec.parse(ascii(text));
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    @Test
    void F31_V13_changeset_글의_모양_오류는_읽기에서_거절한다() {
        String n = "a".repeat(40);
        assertThatThrownBy(() -> ChangesetCodec.parse(ascii("g".repeat(40) + "\nu\n0 0\n\nd"))).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> ChangesetCodec.parse(ascii(n + "\nu\n0 0 nocolon\n\nd"))).isInstanceOf(IOException.class);
    }

    @Test
    void 깨진_manifest_를_읽으면_CORRUPT_이고_충돌하지_않는다() throws Exception {
        RepoBuilder b = new RepoBuilder();
        try {
            try (Transaction tx = Transaction.open(b.layout(), "commit", List.of(), 0)) {
                StoreWriter sw = new StoreWriter(tx);
                byte[] mn = sw.addRevision("00manifest.i", ascii("broken line without nul\n"), -1, -1, 0);
                String cs = java.util.HexFormat.of().formatHex(mn) + "\nu\n0 0\n\nd";
                sw.addRevision("00changelog.i", ascii(cs), -1, -1, 0);
                tx.commit();
            }
            RepoState st = state(b.root);
            assertThatThrownBy(() -> st.manifest(0)).isInstanceOf(IOException.class);
        } finally {
            b.cleanup();
        }
    }

    @Test
    void F60_받은_LFS_표시_개정은_전체_글이다() throws Exception {
        RepoBuilder b = new RepoBuilder();
        try {
            byte[] big = ascii("version https://git-lfs.github.com/spec/v1\noid sha256:" + "1".repeat(64) + "\nsize 5\n");
            try (Transaction tx = Transaction.open(b.layout(), "x", List.of(), 0)) {
                StoreWriter sw = new StoreWriter(tx);
                sw.addRevision("data/f.i", big, -1, -1, 0);
                byte[] second = ascii(new String(big, StandardCharsets.ISO_8859_1).replace("size 5", "size 6"));
                byte[] node = new byte[20];
                node[0] = 9;
                sw.addReceived("data/f.i", node, second, 0, -1, 1, 0x2000);
                tx.commit();
            }
            Revlog rl = Revlog.open(b.root.resolve(".hg/store/data/f.i"), b.root.resolve(".hg/store/data/f.d"));
            assertThat(rl.base(1)).isEqualTo(1);
        } finally {
            b.cleanup();
        }
    }

    @Test
    void F72_판_0_revlog_에도_큰_글을_쓸_수_있다() throws Exception {
        RepoBuilder b = new RepoBuilder("--config", "format.usegeneraldelta=no", "--config", "format.sparse-revlog=no");
        try {
            Path req = b.root.resolve(".hg/requires");
            Files.writeString(req, "");
            Files.writeString(b.root.resolve(".hg/00changelog.i"), "");
            Files.deleteIfExists(b.root.resolve(".hg/store/requires"));
            int len = (32 << 20) + 5;
            Path text = Files.createTempFile(b.root, "big", ".bin");
            byte[] content = new byte[len];
            new Random(1).nextBytes(content);
            content[0] = 'a';
            Files.write(text, content);
            try (Transaction tx = Transaction.open(b.layout(), "x", List.of(), 0)) {
                new StoreWriter(tx).addRevisionFromFile("data/f.i", text, len, -1, -1, 0);
                tx.commit();
            }
            Revlog rl = Revlog.open(b.root.resolve(".hg/data/f.i"), b.root.resolve(".hg/data/f.d"));
            assertThat(rl.version()).isZero();
            assertThat(rl.rawText(0)).isEqualTo(content);
        } finally {
            b.cleanup();
        }
    }

    @Test
    void A54_쓰는_중의_덜_쓰인_색인_항목은_없는_것으로_본다() throws Exception {
        RepoBuilder b = new RepoBuilder();
        try {
            b.commit(Map.of("f", ascii("one\n")), -1, -1, 1);
            Path store = b.root.resolve(".hg/store");
            for (String f : new String[] {"data/f.i", "00manifest.i", "00changelog.i"}) {
                Files.write(store.resolve(f), new byte[] {1, 2, 3}, StandardOpenOption.APPEND);
            }
            assertThatThrownBy(() -> state(b.root)).as("journal 이 없으면 손상").isInstanceOf(IOException.class);
            Files.write(store.resolve("journal"), new byte[0]);
            RepoState st = state(b.root);
            assertThat(st.count()).isEqualTo(1);
            assertThat(st.manifest(0).length()).isPositive();
            assertThat(st.filelog(ascii("f")).content(0)).isEqualTo(ascii("one\n"));
        } finally {
            b.cleanup();
        }
    }

    @Test
    void A56_읽는_동안_분리_전환해도_이미_읽은_색인으로_같은_글을_읽는다() throws Exception {
        RepoBuilder b = new RepoBuilder();
        try {
            byte[] one = ascii("one\n".repeat(40));
            b.commit(Map.of("f", one), -1, -1, 1);
            byte[] two = ascii("one\n".repeat(40) + "two\n");
            b.commit(Map.of("f", two), 0, -1, 2);
            RepoState st = state(b.root);
            var fl = st.filelog(ascii("f"));
            assertThat(fl.revlog().inline()).isTrue();
            byte[] big = new byte[200_000];
            new Random(2).nextBytes(big);
            b.commit(Map.of("f", big), 1, -1, 3);
            assertThat(Files.exists(b.root.resolve(".hg/store/data/f.d"))).isTrue();
            assertThat(fl.content(0)).isEqualTo(one);
            assertThat(fl.content(1)).isEqualTo(two);
            assertThat(fl.revlog().rawTextCached(1, new Revlog.TextCache(1 << 20, 1 << 20))).isEqualTo(two);
            assertThat(fl.revlog().rawPrefix(1, 4)).isEqualTo(ascii("one\n"));
            assertThat(fl.revlog().storedDelta(1)).isNotNull();
        } finally {
            b.cleanup();
        }
    }

    @Test
    void A53_쓰는_중의_obsstore_끝의_덜_쓰인_기록은_무시한다() throws Exception {
        RepoBuilder b = new RepoBuilder();
        try {
            b.commit(Map.of("f", ascii("one\n")), -1, -1, 1);
            Path store = b.root.resolve(".hg/store");
            Files.write(store.resolve("obsstore"), new byte[] {1, 0, 0, 0, 80, 1});
            assertThatThrownBy(() -> state(b.root)).as("journal 이 없으면 B-74 의 오류").isInstanceOf(IOException.class);
            Files.write(store.resolve("journal"), new byte[0]);
            assertThat(state(b.root).count()).isEqualTo(1);
        } finally {
            b.cleanup();
        }
    }

    @Test
    void A41_abort_는_없던_plain_파일을_남기지_않는다() throws Exception {
        RepoBuilder b = new RepoBuilder();
        try {
            try (Transaction tx = Transaction.open(b.layout(), "bookmark", List.of(), 0)) {
                tx.publishReplace(Transaction.ORDER_BOOKMARKS, "plain", "bookmarks", ascii("x\n"), null);
                tx.abort();
            }
            assertThat(Files.exists(b.root.resolve(".hg/bookmarks"), LinkOption.NOFOLLOW_LINKS)).isFalse();
        } finally {
            b.cleanup();
        }
    }

    @Test
    void A62_커밋_지점_뒤의_정리_실패는_반영한_것을_되돌리지_않는다() throws Exception {
        RepoBuilder b = new RepoBuilder();
        try {
            Path store = b.root.resolve(".hg/store");
            Files.writeString(store.resolve("phaseroots"), "old");
            try (Transaction tx = Transaction.open(b.layout(), "phase", List.of(), 0)) {
                tx.publishReplace(Transaction.ORDER_PHASE, "", "phaseroots", ascii("new"), null);
                Path stuck = tx.newTemp("", "stuck.tmp");
                Files.createDirectories(stuck.resolve("child"));
                tx.commit();
            }
            assertThat(Files.readString(store.resolve("phaseroots"))).isEqualTo("new");
            assertThat(Files.exists(store.resolve("undo"))).isTrue();
        } finally {
            b.cleanup();
        }
    }

    @Test
    void C3_요구를_더한_requires_의_mtime_은_늘어난다() throws Exception {
        RepoBuilder b = new RepoBuilder();
        try {
            Path req = b.root.resolve(".hg/store/requires");
            long later = System.currentTimeMillis() / 1000 + 100;
            Files.setLastModifiedTime(req, FileTime.from(later, TimeUnit.SECONDS));
            RequirementsFile.add(RepoLayout.open(b.root), "lfs");
            assertThat(Files.getLastModifiedTime(req).to(TimeUnit.SECONDS)).isGreaterThan(later);
        } finally {
            b.cleanup();
        }
    }
}
