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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.nodemap.PersistentNodemap;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.store.RepoLayout;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S01 section 13: cross-checks the persistent nodemap format against repositories made by real hg 7.2 and Rust 7.2.4. Compares the docket fields of the
 * changelog and of the (non-inline) manifest, and the logical shape of the trie (the folded shape independent of block numbers) with
 * {@code debugnodemap --metadata} and {@code --dump-new}, and checks that the nodemap written by this library is accepted by
 * {@code debugnodemap --check} and {@code verify} of both hg implementations.
 */
@Tag("slow")
class NodemapHgDifferentialTest {
    private static final String[] STD = {"--config", "storage.revlog.persistent-nodemap.slow-path=allow"};

    private static String[] args(String hg, String... rest) {
        List<String> a = new ArrayList<>();
        if (hg.equals("/usr/bin/hg")) {
            a.addAll(List.of(STD));
        }
        a.addAll(List.of(rest));
        return a.toArray(new String[0]);
    }

    private static TestHg.Out run(String hg, Path cwd, String... rest) throws Exception {
        return TestHg.runWith(hg, cwd, args(hg, rest));
    }

    /** The folded shape of the trie, independent of block numbers: empty slot {@code .}, leaf {@code L<revision>}, children {@code (...)}. The root is the last block. */
    static String canon(byte[] data, int dataLen) {
        ByteBuffer b = ByteBuffer.wrap(data);
        StringBuilder sb = new StringBuilder();
        walk(b, dataLen / 64 - 1, sb, 0);
        return sb.toString();
    }

    private static void walk(ByteBuffer b, int block, StringBuilder sb, int depth) {
        assertThat(depth).isLessThan(41);
        sb.append('(');
        for (int i = 0; i < 16; i++) {
            int v = b.getInt(block * 64 + i * 4);
            if (v == -1) {
                sb.append('.');
            } else if (v < -1) {
                sb.append('L').append(-v - 2).append(';');
            } else {
                walk(b, v, sb, depth + 1);
            }
        }
        sb.append(')');
    }

    private record Docket(String uid, long tipRev, long dataLen, long unused, String tipNode) {}

    private static Docket docket(Path store, String name) throws Exception {
        byte[] d = Files.readAllBytes(store.resolve(name + ".n"));
        ByteBuffer b = ByteBuffer.wrap(d);
        assertThat(d[0]).as("판").isEqualTo((byte) 1);
        int uidLen = d[1] & 0xff;
        assertThat(b.getLong(26)).as("tip node 길이").isEqualTo(20);
        return new Docket(new String(d, 34, uidLen, StandardCharsets.ISO_8859_1), b.getLong(2), b.getLong(10), b.getLong(18),
                HexFormat.of().formatHex(d, 34 + uidLen, 34 + uidLen + 20));
    }

    private static Path build(String hg, Path work, String name, boolean big) throws Exception {
        TestHg.Out init = run(hg, work, "init", "--config", "format.use-persistent-nodemap=yes", name);
        assertThat(init.rc()).as(init.out()).isZero();
        Path repo = work.resolve(name);
        if (big) {
            Files.createDirectories(repo.resolve("d"));
            for (int i = 1; i <= 12000; i++) {
                Files.writeString(repo.resolve("d/file-number-with-long-name-" + i + ".txt"), i + "\n");
            }
            assertThat(run(hg, repo, "commit", "-A", "-q", "-m", "big").rc()).isZero();
            for (int k = 1; k <= 5; k++) {
                Files.writeString(repo.resolve("d/file-number-with-long-name-7.txt"), "x" + k + "\n");
                assertThat(run(hg, repo, "commit", "-q", "-m", "two" + k).rc()).isZero();
            }
        } else {
            for (int i = 1; i <= 45; i++) {
                Files.writeString(repo.resolve("f" + i % 7), i + "\n");
                assertThat(run(hg, repo, "commit", "-A", "-q", "-m", "c" + i).rc()).isZero();
            }
        }
        return repo;
    }

    private static void compareWithHg(String hg, Path repo, String name, String flag) throws Exception {
        Path store = repo.resolve(".hg/store");
        Docket d = docket(store, name);
        TestHg.Out meta = run(hg, repo, "debugnodemap", flag, "--metadata");
        assertThat(meta.out()).contains("uid: " + d.uid()).contains("tip-rev: " + d.tipRev()).contains("tip-node: " + d.tipNode())
                .contains("data-length: " + d.dataLen()).contains("data-unused: " + d.unused());
        byte[] disk = Files.readAllBytes(store.resolve(name + "-" + d.uid() + ".nd"));
        assertThat(disk.length).isGreaterThanOrEqualTo((int) d.dataLen());
        assertThat(d.dataLen() % 64).isZero();
        byte[] fresh = TestHg.runBinary(hg, repo, args(hg, "debugnodemap", flag, "--dump-new")).out();
        assertThat(canon(disk, (int) d.dataLen())).as(hg + " " + name + " 디스크와 새로 만든 것의 모양").isEqualTo(canon(fresh, fresh.length));
        RepoLayout layout = RepoLayout.open(repo);
        Revlog rl = Revlog.open(store.resolve(name + ".i"), store.resolve(name + ".d"));
        PersistentNodemap nm = PersistentNodemap.load(layout, name, rl);
        assertThat(nm).as(hg + " " + name + " 읽을 수 있음").isNotNull();
        for (int r = 0; r < rl.count(); r++) {
            assertThat(nm.lookup(rl.node(r))).as("rev " + r).isEqualTo(r);
        }
        assertThat(PersistentNodemap.problems(layout, name, rl)).isEmpty();
    }

    private static List<String> hgs() {
        List<String> l = new ArrayList<>(List.of("/usr/bin/hg"));
        if (TestHg.rustAvailable()) {
            l.add(TestHg.RUST);
        }
        return l;
    }

    @Test
    void changelog_의_도킷과_trie_는_두_hg_의_것과_같은_모양이다() throws Exception {
        assumeTrue(TestHg.available());
        for (String hg : hgs()) {
            Path work = SafeFiles.newTempDir("nmd");
            try {
                Path repo = build(hg, work, "r", false);
                compareWithHg(hg, repo, "00changelog", "-c");
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
    }

    @Test
    void inline_이_아닌_manifest_의_nodemap_도_같고_filelog_에는_nodemap_이_없다() throws Exception {
        assumeTrue(TestHg.available());
        for (String hg : hgs()) {
            Path work = SafeFiles.newTempDir("nmd");
            try {
                Path repo = build(hg, work, "r", true);
                assertThat(Files.exists(repo.resolve(".hg/store/00manifest.d"))).as("manifest 는 분리형").isTrue();
                compareWithHg(hg, repo, "00changelog", "-c");
                compareWithHg(hg, repo, "00manifest", "-m");
                try (var s = Files.walk(repo.resolve(".hg/store/data"))) {
                    assertThat(s.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".n") || n.endsWith(".nd")).toList())
                            .as("filelog 의 nodemap").isEmpty();
                }
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
    }

    @Test
    void 이_라이브러리가_이어_쓴_nodemap_을_두_hg_가_받아들이고_새로_만든_것은_모양이_같다() throws Exception {
        assumeTrue(TestHg.available());
        for (String hg : hgs()) {
            for (boolean fresh : new boolean[] {false, true}) {
                Path work = SafeFiles.newTempDir("nmd");
                try {
                    Path repo = build(hg, work, "r", false);
                    Path store = repo.resolve(".hg/store");
                    if (fresh) {
                        Docket d = docket(store, "00changelog");
                        Files.delete(store.resolve("00changelog.n"));
                        Files.delete(store.resolve("00changelog-" + d.uid() + ".nd"));
                    }
                    RepoLayout layout = RepoLayout.open(repo);
                    for (int i = 0; i < 3; i++) {
                        LayoutAppendTest.appendCommit(layout, "added" + i + ".txt", "c" + i + "\n");
                    }
                    compareWithHg(hg, repo, "00changelog", "-c");
                    for (String h : hgs()) {
                        TestHg.Out c = run(h, repo, "debugnodemap", "-c", "--check");
                        assertThat(c.rc()).as(h + " " + c.out()).isZero();
                        TestHg.Out v = run(h, repo, "verify");
                        assertThat(v.rc()).as(h + " " + v.out()).isZero();
                    }
                } finally {
                    SafeFiles.deleteTree(work);
                }
            }
        }
    }

    @Test
    void 분리형_manifest_에_개정을_더해도_manifest_nodemap_이_두_hg_에서_맞다() throws Exception {
        assumeTrue(TestHg.available());
        for (String hg : hgs()) {
            Path work = SafeFiles.newTempDir("nmd");
            try {
                Path repo = build(hg, work, "r", true);
                RepoLayout layout = RepoLayout.open(repo);
                LayoutAppendTest.appendCommit(layout, "added.txt", "c\n");
                for (String h : hgs()) {
                    TestHg.Out c = run(h, repo, "debugnodemap", "-m", "--check");
                    assertThat(c.rc()).as(h + " 쓴 쪽 " + hg + " " + c.out()).isZero();
                    TestHg.Out v = run(h, repo, "verify");
                    assertThat(v.rc()).as(h + " " + v.out()).isZero();
                }
                compareWithHg(hg, repo, "00manifest", "-m");
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
    }
}
