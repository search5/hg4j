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
package io.github.search5.hg4j.internal.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgRepositoryException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** The {@code HgConfig} implementation (C-8, C-16 to C-20): overrides take precedence, value interpretation, and the environment-variable map. */
class EffectiveConfigTest {
    private Path d;

    @BeforeEach
    void setUp() throws IOException {
        d = SafeFiles.newTempDir("effcfg");
        Files.createDirectories(d.resolve("repo/.hg"));
        Files.writeString(d.resolve("repo/.hg/hgrc"), "[lfs]\nurl = http://evil/\n[ui]\ntimeout = 30\nflag = on\nsize = 2k\n"
                + "[w]\nlist = a, b  \"c d\"\nbad = nope\n");
    }

    @AfterEach
    void tearDown() throws IOException {
        SafeFiles.deleteTree(d);
    }

    private HgEnvironment env(HgEnvironment.Builder b) {
        return b.environmentVariables(Map.of("HGRCPATH", "")).build();
    }

    @Test
    void C8_환경의_덮어쓰기는_저장소_hgrc_보다_우선이다() throws Exception {
        HgEnvironment e = env(HgEnvironment.builder().configOverride("lfs", "url", "null://"));
        EffectiveConfig c = EffectiveConfig.open(e, d.resolve("repo"));
        assertThat(c.get("lfs", "url")).isEqualTo("null://");
        assertThat(c.get("ui", "timeout")).isEqualTo("30");
        assertThat(c.get("ui", "none")).isNull();
        assertThat(c.sections()).contains("lfs", "ui", "w");
    }

    @Test
    void 환경_변수는_map_으로만_본다_HGRCSKIPREPO_가_있으면_저장소_파일을_읽지_않는다() throws Exception {
        HgEnvironment e = HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "HGRCSKIPREPO", "1")).build();
        assertThat(EffectiveConfig.open(e, d.resolve("repo")).sections()).isEmpty();
    }

    @Test
    void 값_해석은_형_접근자가_하고_틀리면_CONFIG_종류의_저장소_예외다() throws Exception {
        EffectiveConfig c = EffectiveConfig.open(env(HgEnvironment.builder()), d.resolve("repo"));
        assertThat(c.getLong("ui", "timeout", 600)).isEqualTo(30);
        assertThat(c.getLong("ui", "absent", 600)).isEqualTo(600);
        assertThat(c.getBoolean("ui", "flag", false)).isTrue();
        assertThat(c.getBoolean("ui", "absent", true)).isTrue();
        assertThat(c.getByteSize("ui", "size", 0)).isEqualTo(2048);
        assertThat(c.getList("w", "list")).containsExactly("a", "b", "c d");
        assertThat(c.getList("w", "absent")).isEmpty();
        assertThatThrownBy(() -> c.getBoolean("w", "bad", true)).isInstanceOfSatisfying(HgRepositoryException.class,
                x -> {
                    assertThat(x.kind()).isEqualTo(HgErrorKind.CONFIG);
                    assertThat(x.getMessage()).isEqualTo("w.bad is not a boolean ('nope')");
                });
        assertThatThrownBy(() -> c.getLong("w", "bad", 0)).isInstanceOf(HgRepositoryException.class);
        assertThatThrownBy(() -> c.getByteSize("w", "bad", 0)).isInstanceOf(HgRepositoryException.class);
    }

    @Test
    void 덮어쓰기_값의_해석_오류도_같은_글이다() throws Exception {
        HgEnvironment e = env(HgEnvironment.builder().configOverride("server", "uncompressed", "maybe"));
        EffectiveConfig c = EffectiveConfig.open(e, null);
        assertThatThrownBy(() -> c.getBoolean("server", "uncompressed", true)).hasMessage("server.uncompressed is not a boolean ('maybe')");
    }
}
