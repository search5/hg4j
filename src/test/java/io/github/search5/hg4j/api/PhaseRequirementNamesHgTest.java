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
 * S01 F-6, S10 R3-26: phase 관련 요구 이름의 거절을 hg 와 견준다. {@code internal-phase} 와 {@code archived-phase}
 * 는 hg 도 모르는 요구이고 같은 첫 줄로 거절한다. {@code internal-phase-2} 는 둘 다 연다. {@code exp-archived-phase} 는 hg 는 열지만
 * 이 라이브러리는 보류 형식이라 거절한다(S01 20절).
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
