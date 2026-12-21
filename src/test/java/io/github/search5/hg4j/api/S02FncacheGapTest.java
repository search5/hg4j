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
 * S02 A-31 / A-32 / S01 F-19: a transaction that creates a new revlog file (.i, and .d once split) puts its line in the fncache before closing, and the fncache is
 * protected by {@code journal.backupfiles}. No line is written to a layout that has no fncache.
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
            byte[] big = new byte[400_000]; // exceeds the inline limit (about 128 KiB), so the revlog is split into .d
            new Random(7).nextBytes(big);
            try (Hg hg = Hg.open(repo, options())) {
                hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("m").setDate(WHEN)
                        .addChange(put("dir/small.txt", "s\n".getBytes(StandardCharsets.UTF_8))).addChange(put("dir/big.bin", big)).call();
            }
            List<String> after = Files.readAllLines(repo.resolve(".hg/store/fncache"));
            assertThat(after).contains("data/dir/small.txt.i", "data/dir/big.bin.i", "data/dir/big.bin.d");
            // A-32: the fncache is protected by journal.backupfiles (after the commit it has moved to undo.backupfiles). It is created for the first time, so the "file did not exist" line
            assertThat(Files.readString(repo.resolve(".hg/store/undo.backupfiles"), StandardCharsets.ISO_8859_1)).contains("\0fncache\0");
            // A-32: the fncache is published before the changelog
            assertThat(io.github.search5.hg4j.internal.txn.Transaction.ORDER_FNCACHE).isLessThan(io.github.search5.hg4j.internal.txn.Transaction.ORDER_CHANGELOG);
            // no temporary file is left behind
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
