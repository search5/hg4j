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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.model.RecoverResult;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S02 A-92: recover also keeps the bookmarks that existed before the transaction and reports that fact. */
class RecoverBookmarksKeptTest {
    @Test
    void recoverSaysThatBookmarksWereNotRolledBack() throws Exception {
        Path root = SafeFiles.newTempDir("b1a-a92");
        try {
            Path hg = root.resolve(".hg");
            Files.createDirectories(hg.resolve("store"));
            Files.writeString(hg.resolve("requires"), "dotencode\nfncache\ngeneraldelta\nrevlogv1\nstore\n");
            Path bookmarks = hg.resolve("bookmarks");
            Files.writeString(bookmarks, "x\n", StandardCharsets.US_ASCII);
            Files.setLastModifiedTime(bookmarks, FileTime.from(System.currentTimeMillis() / 1000 - 60, TimeUnit.SECONDS));
            Files.writeString(hg.resolve("store/journal"), "");
            Files.writeString(hg.resolve("store/journal.backupfiles"), "2\nplain\0bookmarks\0\0" + "0\n");
            OpenOptions o = OpenOptions.defaults()
                    .environment(HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
            try (Hg h = Hg.open(root, o)) {
                RecoverResult r = h.recover().call();
                assertThat(r.recovered()).isTrue();
                assertThat(r.bookmarksNotRolledBack()).isTrue();
            }
            assertThat(Files.readString(bookmarks)).isEqualTo("x\n");
        } finally {
            SafeFiles.deleteTree(root);
        }
    }
}
