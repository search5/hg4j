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
package io.github.search5.hg4j;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** Every main and test source file starts with the standard short Apache-2.0 header (copyright holder as in NOTICE). */
class LicenseHeaderTest {
    static final String HEADER = """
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
            """;

    @Test
    void allMainAndTestSourcesStartWithTheHeader() throws IOException {
        List<Path> files = Stream.of("src/main/java", "src/test/java").flatMap(r -> {
            try (Stream<Path> s = Files.walk(Path.of(r))) {
                return s.filter(p -> p.toString().endsWith(".java")).sorted().toList().stream();
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }).toList();
        assertThat(files).isNotEmpty();
        List<Path> bad = files.stream().filter(p -> {
            try {
                return !Files.readString(p, StandardCharsets.UTF_8).startsWith(HEADER);
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }).toList();
        assertThat(bad).as("files without the license header").isEmpty();
    }

    @Test
    void copyrightLineMatchesNotice() throws IOException {
        assertThat(Files.readString(Path.of("NOTICE"))).contains("Copyright (c) 2026 Andrew Lee");
    }
}
