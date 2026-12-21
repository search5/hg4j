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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgRepositoryException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;
import vectors.Vectors;

/** Verifies through the public API the hooks of an fncache rebuild (S15 A-3) and its rejection (A-5, V-4). */
class RebuildFncacheHooksTest {
    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static List<String> run(String scene) throws Exception {
        Path work = Vectors.bundle("S15", "repos.tar.xz").freshCopy(scene);
        try {
            Path repo = work.resolve(scene);
            Files.writeString(repo.resolve(".hg/hgrc"), "[hooks]\nprewlock = echo prewlock >> .hg/hooklog\nprelock = echo prelock >> .hg/hooklog\n"
                    + "pretxnopen = echo pretxnopen >> .hg/hooklog\npretxnclose = echo pretxnclose >> .hg/hooklog\n"
                    + "txnclose = echo txnclose >> .hg/hooklog\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            try (Hg hg = Hg.open(repo, options())) {
                hg.rebuildFncache().call();
            }
            Path log = repo.resolve(".hg/hooklog");
            return Files.exists(log) ? Files.readAllLines(log) : List.of();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 바뀔_것이_없으면_잠금_훅만_돌고_바뀌면_트랜잭션_훅도_돈다() throws Exception {
        assertThat(run("clean")).containsExactly("prewlock", "prelock");
        assertThat(run("fncache-line-missing")).containsExactly("prewlock", "prelock", "pretxnopen", "pretxnclose", "txnclose");
    }

    @Test
    void 남은_트랜잭션이_있으면_ABANDONED_로_거절한다() throws Exception {
        Path work = Vectors.bundle("S15", "repos.tar.xz").freshCopy("journal-store");
        try (Hg hg = Hg.open(work.resolve("journal-store"), options())) {
            assertThatThrownBy(() -> hg.rebuildFncache().call()).isInstanceOfSatisfying(HgRepositoryException.class,
                    e -> assertThat(e.kind()).isEqualTo(HgErrorKind.ABANDONED));
            assertThat(hg.health().call().interrupted()).isTrue();
            assertThat(hg.verify().call().abandoned()).isTrue();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
