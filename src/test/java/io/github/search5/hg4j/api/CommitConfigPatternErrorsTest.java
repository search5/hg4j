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

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgInternalException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.spi.ContentFilters;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S13 O-11b (a): a malformed pattern in repository settings is a CONFIG refusal of the commit, never INTERNAL. */
class CommitConfigPatternErrorsTest {
    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static FileChange put(String path, String content) {
        return new FileChange.Put(path, FileContent.of(content.getBytes(StandardCharsets.ISO_8859_1)), null);
    }

    @Test
    void aBadLargefilesPatternIsAConfigRefusal() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("cfgpat");
        try {
            Path dir = work.resolve("r");
            assertThat(TestHg.run(work, "init", dir.toString()).rc()).isZero();
            Files.writeString(dir.resolve(".hg/hgrc"), "[extensions]\nlargefiles =\n[largefiles]\npatterns = *.big\nminsize = 1\n");
            Files.writeString(dir.resolve("a.big"), "big\n");
            assertThat(TestHg.run(dir, "add", "--large", "a.big").rc()).isZero();
            assertThat(TestHg.run(dir, "commit", "-m", "one").rc()).isZero(); // the repository now requires largefiles
            String tip = TestHg.run(dir, "log", "-r", "tip", "-T", "{node}").out();
            Files.writeString(dir.resolve(".hg/hgrc"), "[extensions]\nlargefiles =\n[largefiles]\npatterns = re:(\nminsize = 1\n");
            try (Hg hg = Hg.open(dir, options())) {
                assertThatThrownBy(() -> hg.commit().setParent(new ParentSpec.Node(io.github.search5.hg4j.NodeId.fromHex(tip))).setUser(new HgUser("t <t@example.org>"))
                        .setMessage("m").addChange(put("a.txt", "a\n")).call()).isInstanceOfSatisfying(HgRepositoryException.class,
                                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CONFIG))
                        .isNotInstanceOf(HgInternalException.class);
            }
            assertThat(TestHg.run(dir, "log", "-T", "{rev}").out()).isEqualTo("0");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void aBadHgeolPatternIsAConfigRefusal() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("cfgpat");
        try {
            Path dir = work.resolve("r");
            try (Hg hg = Hg.init().setDirectory(dir).setOptions(options()).call()) {
                ContentFilters eol = ContentFilters.builder().builtinEol(true).build();
                assertThatThrownBy(() -> hg.commit().setParent(new ParentSpec.Root()).setUser(new HgUser("t <t@example.org>")).setMessage("m")
                        .setContentFilters(eol).addChange(put(".hgeol", "[patterns]\nre:( = LF\n")).addChange(put("a.txt", "a\r\n")).call())
                        .isInstanceOfSatisfying(HgRepositoryException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CONFIG))
                        .isNotInstanceOf(HgInternalException.class);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
