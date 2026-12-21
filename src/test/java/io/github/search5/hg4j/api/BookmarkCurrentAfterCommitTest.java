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

import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RepoPath;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** Once a bookmark change has been applied, it is not reported as failed when the later update of the active-bookmark file fails (S10 B-39a). */
class BookmarkCurrentAfterCommitTest {
    @Test
    void anUnreadableCurrentFileDoesNotTurnAnAppliedChangeIntoAFailure() throws Exception {
        Path dir = SafeFiles.newTempDir("bmcur-");
        try {
            Path r = dir.resolve("r");
            try (Hg h = Hg.init().setDirectory(r).call()) {
                NodeId node = h.commit().setParent(new ParentSpec.Root()).setUser(new HgUser("t")).setMessage("m")
                        .addChange(new FileChange.Put(RepoPath.of("f"), () -> new ByteArrayInputStream(new byte[] {'f'}), null))
                        .call().node();
                h.bookmark().setName("one").setTarget(node).call();
                Files.createDirectories(r.resolve(".hg/bookmarks.current"));
                assertThat(h.bookmark().setName("one").setDelete(true).call()).isNotNull();
                assertThat(h.bookmarks().call()).isEmpty();
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
