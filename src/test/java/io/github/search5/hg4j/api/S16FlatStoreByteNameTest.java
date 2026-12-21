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
import static org.assertj.core.api.Assertions.catchThrowable;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.RepoPath;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S16 E-4: in a layout without a store, a file whose name cannot be expressed by the file-name encoding fails with an error instead of creating a
 * file under a different name.
 */
class S16FlatStoreByteNameTest {
    @Test
    void aNameThatCannotBecomeAFileNameIsAnErrorNotAnotherFile() throws Exception {
        Path work = SafeFiles.newTempDir("flatname");
        try {
            Path dir = work.resolve("r");
            Files.createDirectories(dir.resolve(".hg"));
            Files.writeString(dir.resolve(".hg/requires"), "generaldelta\nrevlogv1\n");
            try (Hg hg = Hg.open(dir)) {
                byte[] name = {'c', 'a', 'f', (byte) 0xe9};
                Throwable t = catchThrowable(() -> hg.commit().setParent(new ParentSpec.Root()).setUser(new HgUser("a <a@b>"))
                        .setMessage("m").addChange(new FileChange.Put(RepoPath.ofBytes(name), FileContent.of(new byte[] {'x'}), null))
                        .call());
                assertThat(t).isInstanceOf(HgException.class);
            }
            try (Stream<Path> walk = Files.walk(dir)) {
                assertThat(walk.map(p -> p.getFileName().toString()).filter(n -> n.startsWith("caf"))).isEmpty();
            }
            assertThat(dir.resolve(".hg/00changelog.i")).doesNotExist();
            assertThat(dir.resolve(".hg/journal")).doesNotExist();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
