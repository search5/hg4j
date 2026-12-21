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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.internal.TestHg;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * S01 F-6, S10 R3-26: compares with hg the rejection of phase-related requirement names. {@code internal-phase} and {@code archived-phase}
 * are requirements hg does not know either, and both reject them with the same first line. {@code internal-phase-2} is opened by both. {@code exp-archived-phase} is opened by hg,
 * but this library rejects it because it is a deferred format (S01 section 20).
 */
class PhaseRequirementNamesHgTest {

    private static Path repo(Path dir, String name, String requirement) throws Exception {
        Path r = Files.createDirectories(dir.resolve(name));
        assertThat(TestHg.run(r, "init", ".").rc()).isZero();
        Files.writeString(r.resolve(".hg/requires"), requirement + "\n", StandardOpenOption.APPEND);
        return r;
    }

    @Test
    void phase_요구_이름의_거절(@TempDir Path dir) throws Exception {
        assumeTrue(TestHg.available(), "hg 없음");
        for (String name : new String[] {"internal-phase", "archived-phase"}) {
            Path r = repo(dir, name, name);
            TestHg.Out o = TestHg.run(r, "root");
            assertThat(o.rc()).isNotZero();
            String first = o.out().lines().findFirst().orElse("").replaceFirst("^abort: ", "");
            assertThatThrownBy(() -> Hg.open(r)).isInstanceOfSatisfying(HgRepositoryException.class, e -> {
                assertThat(e.kind()).isEqualTo(HgErrorKind.UNSUPPORTED_REQUIREMENT);
                assertThat(e.getMessage()).isEqualTo(first);
            });
        }
        Path known = repo(dir, "known", "internal-phase-2");
        assertThat(TestHg.run(known, "root").rc()).isZero();
        Hg.open(known).close();
        Path held = repo(dir, "held", "exp-archived-phase");
        assertThat(TestHg.run(held, "root").rc()).isZero();
        assertThatThrownBy(() -> Hg.open(held)).isInstanceOfSatisfying(HgRepositoryException.class,
                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.UNSUPPORTED_REQUIREMENT));
    }
}
