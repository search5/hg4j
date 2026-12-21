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
package io.github.search5.hg4j.internal.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** {@code Configure} (S15 11.2): preserves comments and other sections, replaces keys in place, treats an identical value as unchanged, rejects forbidden keys and multi-line values, and writes atomically. */
class ConfigureRulesTest {
    @Test
    void 주석과_다른_절을_보존하고_키_줄만_바꾼다() throws Exception {
        Path dir = SafeFiles.newTempDir("cf");
        try {
            Path rc = dir.resolve("hgrc");
            Files.writeString(rc, "# comment\n[ui]\nusername = a\n\n[server]\n; note\nuncompressed = no\nother = 1\n");
            List<String> changed = Configure.write(rc, List.of(new HgrcEditor.Edit("server", "uncompressed", "yes"),
                    new HgrcEditor.Edit("server", "zliblevel", "3"), new HgrcEditor.Edit("phases", "publish", "no")));
            assertThat(changed).containsExactly("server.uncompressed", "server.zliblevel", "phases.publish");
            assertThat(Files.readString(rc)).isEqualTo("# comment\n[ui]\nusername = a\n\n[server]\n; note\nuncompressed = yes\nother = 1\n"
                    + "zliblevel = 3\n\n[phases]\npublish = no\n");
            assertThat(Configure.write(rc, List.of(new HgrcEditor.Edit("server", "uncompressed", "yes")))).isEmpty();
            assertThat(Configure.write(rc, List.of(new HgrcEditor.Edit("server", "other", null)))).containsExactly("server.other");
            assertThat(Files.readString(rc)).doesNotContain("other = 1");
            try (var s = Files.list(dir)) {
                assertThat(s.map(p -> p.getFileName().toString()).toList()).containsExactly("hgrc");
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void 읽지_않고_무시하는_키와_여러_줄_값은_거절한다() throws Exception {
        Path dir = SafeFiles.newTempDir("cf");
        try {
            Path rc = dir.resolve("hgrc");
            for (String[] kv : new String[][] {{"ui", "ssh"}, {"clone-bundles", "upload-command"}, {"encode", "**.txt"}}) {
                assertThatThrownBy(() -> Configure.write(rc, List.of(new HgrcEditor.Edit(kv[0], kv[1], "x")))).isInstanceOfSatisfying(
                        RepoFormatException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.USAGE));
            }
            assertThatThrownBy(() -> Configure.write(rc, List.of(new HgrcEditor.Edit("ui", "username", "a\nb"))))
                    .isInstanceOf(RepoFormatException.class);
            assertThat(Files.exists(rc)).isFalse();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
