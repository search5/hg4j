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

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** S03 C-15: 다른 철자의 경로로 자기를 포함해도 순환으로 거절한다(깊이 상한까지 가지 않는다). */
class ConfigIncludeAliasCycleTest {
    @TempDir
    Path dir;

    @Test
    void aCycleThroughAnotherSpellingIsACycle() throws IOException {
        Files.createSymbolicLink(dir.resolve("d"), dir);
        Path rc = Files.writeString(dir.resolve("hgrc"), "%include d/hgrc\n");

        ConfigFileReader reader = new ConfigFileReader(new ConfigSet(), Map.of(), user -> null);

        assertThatThrownBy(() -> reader.readTopLevel(rc))
                .isInstanceOf(RepoFormatException.class)
                .hasMessageContaining("cyclic %include of ")
                .hasMessageNotContaining("nested too deeply");
    }
}
