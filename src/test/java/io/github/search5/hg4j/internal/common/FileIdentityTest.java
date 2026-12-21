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
package io.github.search5.hg4j.internal.common;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The file-system check used when extracting archives (S16 P-6b): a name counts as {@code .hg} when the file system resolves it to
 * the same entry as {@code .hg}, even if the naming rules do not recognize that spelling. A hard link stands in for a
 * case-folding file system to create "a different spelling of the same entry".
 */
class FileIdentityTest {
    @TempDir
    Path dir;

    @Test
    void anotherNameOfTheSameEntryAsDotHgIsDetected() throws Exception {
        assertThat(FileIdentity.isDotHg(dir, "other")).isFalse();
        Files.writeString(dir.resolve(".hg"), "x");
        Files.createLink(dir.resolve("other"), dir.resolve(".hg"));
        Files.writeString(dir.resolve("unrelated"), "x");
        Files.createSymbolicLink(dir.resolve("link"), Path.of(".hg"));
        assertThat(FileIdentity.isDotHg(dir, "other")).isTrue();
        assertThat(FileIdentity.isDotHg(dir, "unrelated")).isFalse();
        assertThat(FileIdentity.isDotHg(dir, "missing")).isFalse();
        assertThat(FileIdentity.isDotHg(dir, "link")).isFalse(); // symbolic links are not followed
    }
}
