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
package io.github.search5.hg4j.internal.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.internal.TestHg;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import vectors.SafeFiles;

/**
 * S15 I-14: if {@code init} dies at any point where it places a file, the leftover {@code .hg} cannot be opened (the real hg 7.2 also
 * refuses a half-built repository that has {@code 00changelog.i}, with {@code unknown version (65535)}), and {@code requires} only
 * ever appears fully written.
 */
class InitInterruptedTest {
    private static final class Killed extends Error {
        private static final long serialVersionUID = 1L;
    }

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static List<String> steps(Path dir, RepoInit.Spec spec) throws Exception {
        List<String> seen = new ArrayList<>();
        RepoInit.create(dir, spec, seen::add);
        return seen;
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"", "use-share-safe", "usestore"})
    void 어느_지점에서_죽어도_반쯤_된_저장소는_열리지_않는다(String off) throws Exception {
        Path work = SafeFiles.newTempDir("init-killed");
        try {
            var config = new io.github.search5.hg4j.internal.config.ConfigSet();
            if (!off.isEmpty()) {
                config.set("format", off, "false");
            }
            RepoInit.Spec spec = RepoInit.specFrom(new io.github.search5.hg4j.internal.config.EffectiveConfig(config, Map.of()));
            List<String> steps = steps(work.resolve("whole"), spec);
            assertThat(steps).last().isEqualTo("requires");
            if (off.isEmpty()) {
                assertThat(steps).containsExactly("store/requires", "00changelog.i", "requires");
            }
            assertThat(work.resolve("whole/.hg/requires.new")).doesNotExist();
            for (int i = 0; i < steps.size(); i++) {
                String at = steps.get(i);
                Path dir = work.resolve("killed" + i);
                assertThatThrownBy(() -> RepoInit.create(dir, spec, s -> {
                    if (s.equals(at)) {
                        throw new Killed();
                    }
                })).isInstanceOf(Killed.class);
                assertThat(dir.resolve(".hg/requires")).as(at).doesNotExist();
                assertThatThrownBy(() -> {
                    try (Hg hg = Hg.open(dir, options())) {
                        hg.tip().call();
                    }
                }).as("죽은 지점 %s", at).isInstanceOf(HgRepositoryException.class);
                assertThatThrownBy(() -> RepoInit.create(dir, spec)).as(at).hasMessageContaining("already exists");
                if (TestHg.available() && Files.exists(dir.resolve(".hg/00changelog.i"))) {
                    assertThat(TestHg.run(dir, "log").rc()).as("hg 도 거절: " + at).isNotZero();
                }
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
