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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S16 S-8a: a pattern file just below its limits is accepted and one just above is rejected (R3b2-51). */
class PatternFileLimitBoundaryTest {
    private static boolean matches(Path root, String file) {
        return FilePatterns.pathArguments(root, List.of("include:" + file), null).matches("x".getBytes(StandardCharsets.UTF_8));
    }

    private static void refused(Path root, String file) {
        assertThatThrownBy(() -> matches(root, file)).isInstanceOf(HgInputException.class)
                .satisfies(e -> assertThat(((HgInputException) e).kind()).isEqualTo(HgInputException.Kind.RESOURCE));
    }

    private static void chain(Path root, String name, int length) throws Exception {
        for (int i = 0; i < length; i++) {
            Files.writeString(root.resolve(name + i), i + 1 < length ? "include:" + name + (i + 1) + "\n" : "glob:x\n");
        }
    }

    @Test
    void depthFileSizeAndPatternCount() throws Exception {
        Path root = SafeFiles.newTempDir("patlimit-");
        try {
            chain(root, "d", 16);
            assertThat(matches(root, "d0")).isTrue();
            chain(root, "e", 17);
            refused(root, "e0");
            String line = "glob:x\n";
            Files.writeString(root.resolve("full"), line + "#".repeat((1 << 20) - line.length()));
            assertThat(matches(root, "full")).isTrue();
            Files.writeString(root.resolve("over"), line + "#".repeat((1 << 20) - line.length() + 1));
            refused(root, "over");
            // the count includes the one include: given as an argument
            Files.writeString(root.resolve("many"), "x\n".repeat(99_999));
            assertThat(matches(root, "many")).isTrue();
            Files.writeString(root.resolve("more"), "x\n".repeat(100_000));
            refused(root, "more");
        } finally {
            SafeFiles.deleteTree(root);
        }
    }
}
