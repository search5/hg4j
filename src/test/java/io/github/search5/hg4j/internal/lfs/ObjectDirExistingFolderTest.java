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
package io.github.search5.hg4j.internal.lfs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A failed upload does not delete a folder that was already there (S09 supplement of 2026-12-09). */
class ObjectDirExistingFolderTest {

    @Test
    void aFailedPutKeepsAFolderThatWasAlreadyThere(@TempDir Path dir) throws Exception {
        LfsObjectDir objects = LfsObjectDir.at(dir);
        String name = "a".repeat(64);
        Path folder = objects.path(name).getParent();
        Files.createDirectories(folder);
        assertThatThrownBy(() -> objects.put(name, new ByteArrayInputStream(new byte[] {1}), 1, -1))
                .isInstanceOf(ObjectStoreException.class);
        assertThat(folder).isDirectory();
    }
}
