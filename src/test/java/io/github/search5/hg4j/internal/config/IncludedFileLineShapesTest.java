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

import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S03 section 4: the line shapes of a file read through {@code %include} and the line numbers in its errors, matching hg 7.2 observations (2026-12-08). */
class IncludedFileLineShapesTest {
    private static Path write(Path dir, String name, String latin1) throws IOException {
        return Files.write(dir.resolve(name), latin1.getBytes(StandardCharsets.ISO_8859_1));
    }

    @Test
    void nelAndLsAreNotLineEndsInAnIncludedFile() throws Exception {
        Path d = SafeFiles.newTempDir("incline-");
        try {
            write(d, "i.rc", "[ui]\rusername = aÂ\u0085bâ\u0080¨c\n");
            Path top = write(d, "top.rc", "%include i.rc\n");
            String v = ConfigLoader.load(Map.of("HGRCPATH", top.toString()), null).config().get("ui", "username");
            assertThat(v).isEqualTo("a\u0085b c");
        } finally {
            SafeFiles.deleteTree(d);
        }
    }

    @Test
    void theErrorLineOfAnIncludedFileCountsBareCarriageReturns() throws Exception {
        Path d = SafeFiles.newTempDir("incline-");
        try {
            write(d, "c.rc", "[ui]\rusername = a\r bad\r\r x\r");
            Path top = write(d, "top.rc", "%include c.rc\n");
            assertThatThrownBy(() -> ConfigLoader.load(Map.of("HGRCPATH", top.toString()), null))
                    .isInstanceOf(RepoFormatException.class).hasMessageContaining("c.rc:5: unexpected leading whitespace:  x");
        } finally {
            SafeFiles.deleteTree(d);
        }
    }
}
