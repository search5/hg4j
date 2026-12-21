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
import io.github.search5.hg4j.internal.config.ConfigSet;
import io.github.search5.hg4j.internal.config.EffectiveConfig;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** Spec-gap tests for S15: the {@code usestore} row of 2.2 and the forbidden configure keys and sections of I-16. */
class S15SpecGapTest {
    private static EffectiveConfig cfg(Map<String, Map<String, String>> sections) {
        return new EffectiveConfig(new ConfigSet(), sections);
    }

    @Test
    void S15_2_2_usestore_no_이면_bookmarks_in_store_도_끈다() throws Exception {
        Path dir = SafeFiles.newTempDir("s15us");
        try {
            var spec = RepoInit.specFrom(cfg(Map.of("format", Map.of("usestore", "no", "bookmarks-in-store", "yes"))));
            assertThat(spec.useStore()).isFalse();
            assertThat(spec.bookmarksInStore()).isFalse();
            Path repo = dir.resolve("r");
            RepoInit.create(repo, spec); // the conflicting combination is not rejected; the repository is created
            String req = Files.readString(repo.resolve(".hg/requires"));
            assertThat(req).doesNotContain("bookmarksinstore").doesNotContain("store").doesNotContain("fncache");
            // Contrast: without turning usestore off, bookmarks-in-store stays on
            var on = RepoInit.specFrom(cfg(Map.of("format", Map.of("bookmarks-in-store", "yes"))));
            assertThat(on.bookmarksInStore()).isTrue();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void S15_I_16_configure_금지_키와_절은_모두_USAGE_이고_hgrc_는_만들어지지_않는다() throws Exception {
        Path dir = SafeFiles.newTempDir("s15cf");
        try {
            Path rc = dir.resolve("hgrc");
            String[][] keys = {{"ui", "ssh"}, {"clone-bundles", "upload-command"}, {"clone-bundles", "delete-command"}, {"ui", "merge"},
                {"ui", "editor"}, {"ui", "pager"}, {"ui", "formatted"}, {"encode", "**.txt"}, {"decode", "**.txt"}, {"merge-tools", "x.executable"},
                {"pager", "pager"}};
            for (String[] kv : keys) {
                assertThatThrownBy(() -> Configure.write(rc, List.of(new HgrcEditor.Edit(kv[0], kv[1], "x")))).as(kv[0] + "." + kv[1])
                        .isInstanceOfSatisfying(RepoFormatException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.USAGE));
            }
            for (String v : new String[] {"a\nb", "a\rb", "a\0b"}) {
                assertThatThrownBy(() -> Configure.write(rc, List.of(new HgrcEditor.Edit("ui", "username", v)))).as("값 " + v.length())
                        .isInstanceOfSatisfying(RepoFormatException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.USAGE));
            }
            assertThat(Files.exists(rc)).as("거절하면 hgrc 를 만들지 않는다").isFalse();
            // A neighboring key that is not forbidden is written normally
            assertThat(Configure.write(rc, List.of(new HgrcEditor.Edit("ui", "username", "u")))).containsExactly("ui.username");
            String before = Files.readString(rc);
            assertThatThrownBy(() -> Configure.write(rc, List.of(new HgrcEditor.Edit("ui", "username", "v"), new HgrcEditor.Edit("ui", "editor", "vi"))))
                    .isInstanceOf(RepoFormatException.class);
            assertThat(Files.readString(rc)).as("한 건이라도 금지면 전체가 불변").isEqualTo(before);
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
