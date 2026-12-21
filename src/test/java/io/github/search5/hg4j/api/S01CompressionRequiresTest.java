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
import java.util.Map;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S01 F-63: the compression kind of a new chunk follows the requirements. With {@code revlog-compression-zstd} it is zstd, without it zlib; {@code exp-compression-zstd} also means zstd, and that
 * name is left as it is without adding {@code revlog-compression-zstd}.
 */
class S01CompressionRequiresTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static int firstChunkByte(Path repo) throws Exception {
        byte[] i = Files.readAllBytes(repo.resolve(".hg/store/data/f.i"));
        return i[64] & 0xff; // first revision of an inline revlog: the compressed chunk follows the 64-byte index entry
    }

    private static TreeSet<String> requires(Path repo) throws Exception {
        TreeSet<String> all = new TreeSet<>(Files.readAllLines(repo.resolve(".hg/requires")));
        if (Files.exists(repo.resolve(".hg/store/requires"))) {
            all.addAll(Files.readAllLines(repo.resolve(".hg/store/requires")));
        }
        return all;
    }

    private static void commitCompressible(Path repo) throws Exception {
        try (Hg hg = Hg.open(repo, options())) {
            NodeId tip = hg.tip().call();
            hg.commit().setParent(tip.isZero() ? new ParentSpec.Root() : new ParentSpec.Node(tip)).setUser(USER).setMessage("m").setDate(WHEN)
                    .addChange(new FileChange.Put("f", FileContent.of("the same line again and again\n".repeat(400).getBytes(StandardCharsets.UTF_8)), null))
                    .call();
        }
    }

    @Test
    void S01_F_63_압축_종류는_requires_를_따르고_exp_compression_zstd_는_이름을_바꾸지_않는다() throws Exception {
        Path w = SafeFiles.newTempDir("f63");
        try {
            // zlib: the requirements have no zstd
            Path zl = w.resolve("zlib");
            Hg.init().setDirectory(zl).setOptions(OpenOptions.defaults().environment(HgEnvironment.builder()
                    .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).configOverride("format", "revlog-compression", "zlib").build())).call().close();
            assertThat(requires(zl)).doesNotContain("revlog-compression-zstd", "exp-compression-zstd");
            commitCompressible(zl);
            assertThat(firstChunkByte(zl)).as("zlib 조각의 첫 바이트").isEqualTo('x');
            // revlog-compression-zstd
            Path zs = w.resolve("zstd");
            Hg.init().setDirectory(zs).setOptions(OpenOptions.defaults().environment(HgEnvironment.builder()
                    .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).configOverride("format", "revlog-compression", "zstd").build())).call().close();
            assertThat(requires(zs)).contains("revlog-compression-zstd");
            commitCompressible(zs);
            assertThat(firstChunkByte(zs)).as("zstd 프레임 첫 바이트").isEqualTo(0x28);
            // exp-compression-zstd: it cannot be created, so rewrite the requires line of a zlib repository
            Path ex = w.resolve("exp");
            Hg.init().setDirectory(ex).setOptions(OpenOptions.defaults().environment(HgEnvironment.builder()
                    .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).configOverride("format", "revlog-compression", "zlib").build())).call().close();
            Path storeReq = ex.resolve(".hg/store/requires");
            Path req = Files.exists(storeReq) ? storeReq : ex.resolve(".hg/requires");
            Files.writeString(req, Files.readString(req) + "exp-compression-zstd\n");
            commitCompressible(ex);
            assertThat(firstChunkByte(ex)).as("exp-compression-zstd 도 zstd").isEqualTo(0x28);
            assertThat(requires(ex)).as("이름을 바꾸거나 더하지 않는다").contains("exp-compression-zstd").doesNotContain("revlog-compression-zstd");
            assertThat(Arrays.asList(Files.readString(req).split("\n"))).contains("exp-compression-zstd").doesNotContain("revlog-compression-zstd");
        } finally {
            SafeFiles.deleteTree(w);
        }
    }
}
