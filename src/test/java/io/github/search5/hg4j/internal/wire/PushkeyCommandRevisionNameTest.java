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
package io.github.search5.hg4j.internal.wire;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * S10 B-57, S05 6.2: the wire {@code pushkey} command that creates or moves a bookmark also rejects names that read as a revision
 * specifier ({@code :}, {@code tip}, {@code .}, {@code null}, integers), just as the part does. Deleting such a name is accepted.
 */
class PushkeyCommandRevisionNameTest {
    @Test
    void thePushkeyCommandRefusesNamesThatReadAsRevisions() throws Exception {
        try (WireFixture f = WireFixture.of("X-fork", "")) {
            Path marks = f.repo.resolve(".hg/bookmarks");
            Files.deleteIfExists(marks);
            String tip = f.text(f.http("heads")).trim().split(" ")[0];
            for (String name : new String[] {"a:b", "tip", ".", "null", "5", "-1", "007"}) {
                var got = f.http("pushkey", "namespace", "bookmarks", "key", name, "old", "", "new", tip);
                assertThat(f.text(got)).as(name).startsWith("0\n");
                assertThat(Files.exists(marks) ? Files.readString(marks, StandardCharsets.UTF_8) : "").as(name)
                        .doesNotContain(" " + name + "\n");
            }
            // An existing bookmark with such a name can still be deleted
            Files.writeString(marks, tip + " 5\n");
            assertThat(f.text(f.http("pushkey", "namespace", "bookmarks", "key", "5", "old", tip, "new", ""))).startsWith("1\n");
            assertThat(Files.readString(marks, StandardCharsets.UTF_8)).isEmpty();
        }
    }
}
