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
package io.github.search5.hg4j.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S02 A-31 / A-32 / S01 F-19: 새 revlog 파일(.i, 분리되면 .d)을 만드는 트랜잭션은 닫기 전에 fncache 에 그 줄을 두고, fncache 는
 * {@code journal.backupfiles} 로 보호한다. fncache 가 없는 배치에는 줄을 쓰지 않는다.
 */
class S02FncacheGapTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static FileChange put(String path, byte[] data) {
        return new FileChange.Put(path, FileContent.of(data), null);
    }

    @Test
    void S02_A_31_A_32_새_i_와_분리된_d_줄은_닫기_전에_fncache_에_있고_backupfiles_가_fncache_를_보호한다() throws Exception {
        Path w = SafeFiles.newTempDir("s02a31");
        try {
            Path repo = w.resolve("r");
            Hg.init().setDirectory(repo).setOptions(options()).call().close();
            byte[] big = new byte[400_000]; // 인라인 한도(약 128 KiB)를 넘겨 .d 로 분리
            new Random(7).nextBytes(big);
            try (Hg hg = Hg.open(repo, options())) {
                hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("m").setDate(WHEN)
                        .addChange(put("dir/small.txt", "s\n".getBytes(StandardCharsets.UTF_8))).addChange(put("dir/big.bin", big)).call();
            }
            List<String> after = Files.readAllLines(repo.resolve(".hg/store/fncache"));
            assertThat(after).contains("data/dir/small.txt.i", "data/dir/big.bin.i", "data/dir/big.bin.d");
            // A-32: fncache 는 journal.backupfiles 로 보호된다(커밋이 끝나면 undo.backupfiles 로 옮겨져 있다). 처음 만들어지므로 "없던 파일" 줄
            assertThat(Files.readString(repo.resolve(".hg/store/undo.backupfiles"), StandardCharsets.ISO_8859_1)).contains("\0fncache\0");
            // A-32: fncache 게시는 changelog 게시보다 앞선 순서다
            assertThat(io.github.search5.hg4j.internal.txn.Transaction.ORDER_FNCACHE).isLessThan(io.github.search5.hg4j.internal.txn.Transaction.ORDER_CHANGELOG);
            // 임시 파일이 남지 않는다
            try (var s = Files.list(repo.resolve(".hg/store"))) {
                assertThat(s.map(p -> p.getFileName().toString()).filter(n -> n.startsWith("fncache")).toList()).containsExactly("fncache");
            }
        } finally {
            SafeFiles.deleteTree(w);
        }
    }

    @Test
    void S01_F_19_fncache_없는_저장소에는_fncache_파일을_만들지_않는다() throws Exception {
        Path w = SafeFiles.newTempDir("s01f19");
        try {
            Path repo = w.resolve("r");
            HgEnvironment env = HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                    .configOverride("format", "usefncache", "no").configOverride("format", "dotencode", "no").build();
            Hg.init().setDirectory(repo).setOptions(OpenOptions.defaults().environment(env)).call().close();
            assertThat(Files.readString(repo.resolve(".hg/requires"))).doesNotContain("fncache");
            try (Hg hg = Hg.open(repo, OpenOptions.defaults().environment(env))) {
                NodeId n = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("m").setDate(WHEN)
                        .addChange(put("a.txt", "a\n".getBytes(StandardCharsets.UTF_8))).call().node();
                assertThat(hg.tip().call()).isEqualTo(n);
            }
            assertThat(Files.exists(repo.resolve(".hg/store/fncache"))).isFalse();
            assertThat(Arrays.asList(Files.readString(repo.resolve(".hg/requires")).split("\n"))).doesNotContain("fncache", "dotencode");
        } finally {
            SafeFiles.deleteTree(w);
        }
    }
}
