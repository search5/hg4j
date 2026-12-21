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
package io.github.search5.hg4j.internal.nodemap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.search5.hg4j.internal.TestRepos;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import io.github.search5.hg4j.internal.store.RepoLayout;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S01 section 13: reading a persistent nodemap (golden repositories nodemap-R and nodemap-S) and handling of damage (F-74, an implementation test item). */
class PersistentNodemapTest {
    private static Path dataFile(Path store) throws IOException {
        try (Stream<Path> s = Files.list(store)) {
            return s.filter(p -> p.getFileName().toString().matches("00changelog-.*\\.nd")).findFirst().orElseThrow();
        }
    }

    private static Revlog changelog(RepoLayout l) throws IOException {
        return Revlog.open(l.storeDir().resolve("00changelog.i"), l.storeDir().resolve("00changelog.d"));
    }

    @Test
    void 정답_저장소의_모든_개정이_trie_로_자기_번호에_풀린다() throws Exception {
        Path dir = TestRepos.s01Repos2();
        try {
            for (String repo : new String[] {"nodemap-R", "nodemap-S"}) {
                RepoLayout l = RepoLayout.open(dir.resolve(repo));
                Revlog rl = changelog(l);
                PersistentNodemap nm = PersistentNodemap.load(l, "00changelog", rl);
                assertThat(nm).as(repo).isNotNull();
                assertThat(rl.count()).isEqualTo(15);
                for (int r = 0; r < rl.count(); r++) {
                    assertThat(nm.lookup(rl.node(r))).as(repo + " " + r).isEqualTo(r);
                    assertThat(nm.find(rl.node(r), true)).isEqualTo(r);
                }
                byte[] missing = rl.node(3);
                missing[19] ^= 1;
                missing[0] ^= 0x10;
                assertThat(nm.lookup(missing)).isEqualTo(-1);
                assertThat(nm.find(missing, true)).isEqualTo(-1);
                assertThat(PersistentNodemap.problems(l, "00changelog", rl)).isEmpty();
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void 요구가_없는_저장소에_남은_nodemap_파일은_무시한다_F34() throws Exception {
        Path dir = TestRepos.s01Repos2();
        try {
            Path src = dir.resolve("nodemap-S/.hg/store");
            Path dst = dir.resolve("chain-a-S/.hg/store");
            Files.copy(src.resolve("00changelog.n"), dst.resolve("00changelog.n"));
            Files.copy(dataFile(src), dst.resolve(dataFile(src).getFileName()));
            RepoLayout l = RepoLayout.open(dir.resolve("chain-a-S"));
            assertThat(PersistentNodemap.load(l, "00changelog", changelog(l))).isNull();
            assertThat(PersistentNodemap.problems(l, "00changelog", changelog(l))).isEmpty();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    private interface Damage {
        void apply(Path store) throws IOException;
    }

    /** On a damaged repository the default mode still answers every lookup correctly, strict mode raises an error when strictFails is set, and verify warns in both. */
    private static void damaged(String name, Damage d, boolean strictFails) throws Exception {
        Path dir = TestRepos.s01Repos2();
        try {
            d.apply(dir.resolve("nodemap-R/.hg/store"));
            RepoLayout l = RepoLayout.open(dir.resolve("nodemap-R"));
            Revlog rl = changelog(l);
            PersistentNodemap nm = PersistentNodemap.load(l, "00changelog", rl);
            for (int r = 0; r < rl.count(); r++) {
                if (nm == null) {
                    assertThat(rl.find(rl.node(r))).as(name).isEqualTo(r);
                } else {
                    assertThat(nm.find(rl.node(r), false)).as(name + " 기본 " + r).isEqualTo(r);
                }
            }
            if (strictFails) {
                assertThat(nm).as(name).isNotNull();
                assertThrows(RepoFormatException.class, () -> {
                    for (int r = 0; r < rl.count(); r++) {
                        nm.find(rl.node(r), true);
                    }
                }, name);
            } else if (nm != null) {
                for (int r = 0; r < rl.count(); r++) {
                    assertThat(nm.find(rl.node(r), true)).as(name + " 엄격 " + r).isEqualTo(r);
                }
            }
            assertThat(PersistentNodemap.problems(l, "00changelog", rl)).as(name + " verify 경고").isNotEmpty();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void 손상_뿌리_블록_앞_12바이트를_0xff_로_채움() throws Exception {
        // In the golden repository the first block of the data file already starts with 12 bytes of 0xff (empty slots), so editing the start of the file changes nothing.
        // Instead the first 12 bytes of the root block that revisions hang from (the last 64 bytes) are blanked.
        damaged("뿌리 블록 앞 12바이트 ff", store -> {
            Path f = dataFile(store);
            byte[] b = Files.readAllBytes(f);
            Arrays.fill(b, b.length - 64, b.length - 64 + 12, (byte) 0xff);
            Files.write(f, b);
        }, true);
    }

    @Test
    void 손상_데이터_전체를_0으로() throws Exception {
        damaged("전체 0", store -> {
            Path f = dataFile(store);
            Files.write(f, new byte[(int) Files.size(f)]);
        }, true);
    }

    @Test
    void 손상_도킷_쓰레기() throws Exception {
        damaged("도킷 쓰레기", store -> Files.write(store.resolve("00changelog.n"), "garbage-garbage-garbage".getBytes()), false);
    }

    @Test
    void 손상_데이터_파일_삭제() throws Exception {
        damaged("데이터 삭제", store -> Files.delete(dataFile(store)), false);
    }

    /** B-31: the pre-close view inside a hook follows the {@code .n.a} docket. Even when the main docket is intact, strict mode catches a pre-close docket whose data is inconsistent. */
    @Test
    void 닫기_전_모습은_n_a_도킷을_읽는다_B31() throws Exception {
        Path dir = TestRepos.s01Repos2();
        try {
            Path store = dir.resolve("nodemap-R/.hg/store");
            byte[] docket = Files.readAllBytes(store.resolve("00changelog.n"));
            int uidLen = docket[1] & 0xff;
            byte[] pendingDocket = docket.clone();
            for (int i = 0; i < uidLen; i++) {
                pendingDocket[34 + i] = (byte) 'z';
            }
            Files.write(store.resolve("00changelog.n.a"), pendingDocket);
            Path data = dataFile(store);
            Files.write(store.resolve("00changelog-" + "z".repeat(uidLen) + ".nd"), new byte[(int) Files.size(data)]);
            RepoLayout l = RepoLayout.open(dir.resolve("nodemap-R"));
            Revlog rl = changelog(l);
            Revlog.NodeCheck normal = PersistentNodemap.strictCheck(l, "00changelog", rl, false);
            Revlog.NodeCheck pending = PersistentNodemap.strictCheck(l, "00changelog", rl, true);
            assertThat(normal).isNotNull();
            assertThat(pending).isNotNull();
            for (int r = 0; r < rl.count(); r++) {
                normal.check(rl.node(r), r);
            }
            assertThat(PersistentNodemap.load(l, "00changelog", rl, true)).isNotNull();
            assertThrows(java.io.UncheckedIOException.class, () -> pending.check(rl.node(3), 3));
            // without .n.a the main docket is read
            Files.delete(store.resolve("00changelog.n.a"));
            Revlog.NodeCheck fallback = PersistentNodemap.strictCheck(l, "00changelog", rl, true);
            for (int r = 0; r < rl.count(); r++) {
                fallback.check(rl.node(r), r);
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void 도킷의_tip_이_이력과_어긋나면_쓰지_않는다() throws Exception {
        Path dir = TestRepos.s01Repos2();
        try {
            Path f = dir.resolve("nodemap-R/.hg/store/00changelog.n");
            byte[] b = Files.readAllBytes(f);
            b[b.length - 1] ^= 1; // last byte of the tip node
            Files.write(f, b);
            RepoLayout l = RepoLayout.open(dir.resolve("nodemap-R"));
            assertThat(PersistentNodemap.load(l, "00changelog", changelog(l))).isNull();
            assertThat(PersistentNodemap.problems(l, "00changelog", changelog(l))).isNotEmpty();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
