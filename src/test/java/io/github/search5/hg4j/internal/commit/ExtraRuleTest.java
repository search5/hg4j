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
package io.github.search5.hg4j.internal.commit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.write.FileChange;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S17 U9 (RT-56): a changeset made by the library refuses extra entries that would change meaning when read back. */
class ExtraRuleTest {
    private static void commit(Hg hg, String key, byte[] value) throws Exception {
        hg.commit().setParent(new io.github.search5.hg4j.write.ParentSpec.Root()).setUser(new io.github.search5.hg4j.HgUser("Tester <t@example.org>")).setMessage("m").setDate(java.time.OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, java.time.ZoneOffset.UTC))
                .addChange(new FileChange.Put("f" + System.nanoTime(), FileContent.of("x\n".getBytes(StandardCharsets.UTF_8)), null))
                .addExtra(key, value).call();
    }

    @Test
    void keysWithColonNulOrNewlineAndValuesWithNulAreRefused() throws Exception {
        Path root = SafeFiles.newTempDir("extra");
        try (Hg hg = Hg.init().setDirectory(root.resolve("r")).call()) {
            byte[] ok = "v".getBytes(StandardCharsets.UTF_8);
            for (String key : new String[] {"", ":", "a:b", "a\0b", "a\nb", "branch", "close"}) {
                assertThatThrownBy(() -> commit(hg, key, ok)).as("key %s", key.replace("\0", "NUL").replace("\n", "NL"))
                        .isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.EXTRA));
            }
            assertThatThrownBy(() -> commit(hg, "k", new byte[] {'a', 0, 'b'}))
                    .isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.EXTRA));
            commit(hg, "topic", "a/b".getBytes(StandardCharsets.UTF_8));
            commit(hg, "topic-namespace", new byte[0]);
        } finally {
            SafeFiles.deleteTree(root);
        }
    }
}
