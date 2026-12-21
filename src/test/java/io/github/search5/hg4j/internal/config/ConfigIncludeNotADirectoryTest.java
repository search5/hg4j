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

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S03 C-13a: a {@code %include} target whose path passes through an ordinary file is an error; one whose middle directory is missing is ignored. */
class ConfigIncludeNotADirectoryTest {
    @Test
    void aFileInTheMiddleOfTheIncludedPathIsAnError() throws Exception {
        Path d = SafeFiles.newTempDir("inc13a");
        try {
            Path hg = Files.createDirectories(d.resolve("repo/.hg"));
            Files.writeString(hg.resolve("m.rc"), "[a]\nk=1\n");
            Files.writeString(hg.resolve("hgrc"), "[x]\nk=1\n%include m.rc/x\n");
            for (String written : new String[] {"m.rc/x", "m.rc/nodir/x"}) {
                Files.writeString(hg.resolve("hgrc"), "[x]\n%include " + written + "\n");
                assertThatThrownBy(() -> ConfigLoader.load(Map.of("HGRCPATH", ""), d.resolve("repo")))
                        .isInstanceOfSatisfying(RepoFormatException.class, e -> {
                            assertThat(e.kind()).isEqualTo(HgErrorKind.CONFIG);
                            assertThat(e.getMessage()).contains(":2: cannot include " + written + " (Not a directory)");
                        });
            }
            Files.writeString(hg.resolve("hgrc"), "[x]\n%include nodir/x\nk=2\n");
            assertThat(ConfigLoader.load(Map.of("HGRCPATH", ""), d.resolve("repo")).config().get("x", "k")).isEqualTo("2");
            // if the top-level config file is "file/x" it is skipped (C-6)
            Files.writeString(hg.resolve("hgrc"), "[x]\nk=3\n");
            assertThat(ConfigLoader.load(Map.of("HGRCPATH", hg.resolve("m.rc/x").toString()), d.resolve("repo")).config()
                    .get("x", "k")).isEqualTo("3");
        } finally {
            SafeFiles.deleteTree(d);
        }
    }
}
