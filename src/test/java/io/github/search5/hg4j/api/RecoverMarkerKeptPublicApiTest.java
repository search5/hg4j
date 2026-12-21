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

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.model.RecoverResult;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S02 A-91: before deleting the marker of an unfinished rollback, the public API {@code recover()} re-checks the undo lengths against the actual lengths; if the
 * state is still half-rolled-back it keeps the marker and reports {@code markerKept}. If they match, it deletes the marker.
 */
class RecoverMarkerKeptPublicApiTest {
    @Test
    void aHalfRolledBackUndoKeepsTheMarkerAndConsistentLengthsClearIt() throws Exception {
        Path dir = SafeFiles.newTempDir("rkept-");
        try {
            Path repo = dir.resolve("r");
            Hg.init().setDirectory(repo).call().close();
            try (Hg hg = Hg.open(repo)) {
                hg.commit().setParent(new ParentSpec.Root()).setUser(new HgUser("a <a@b>")).setMessage("m")
                        .setDate(Instant.EPOCH.atOffset(ZoneOffset.UTC))
                        .addChange(new FileChange.Put("a", FileContent.of("aaaa\n".getBytes()), null))
                        .addChange(new FileChange.Put("b", FileContent.of("bbbb\n".getBytes()), null)).call();
                Path store = repo.resolve(".hg/store");
                Path a = store.resolve("data/a.i");
                Path b = store.resolve("data/b.i");
                long la = Files.size(a);
                long lb = Files.size(b);
                Path marker = store.resolve("rollback-incomplete");
                // some files match the recorded length (b) and some are longer (a): a half-rolled-back state
                Files.writeString(store.resolve("undo"), "data/a.i\0" + (la - 1) + "\ndata/b.i\0" + lb + "\n", StandardCharsets.ISO_8859_1);
                Files.write(marker, new byte[0]);
                RecoverResult kept = hg.recover().call();
                assertThat(kept.markerKept()).isTrue();
                assertThat(kept.markerCleared()).isFalse();
                assertThat(marker).exists();
                // when everything matches, the marker is deleted
                Files.writeString(store.resolve("undo"), "data/a.i\0" + la + "\ndata/b.i\0" + lb + "\n", StandardCharsets.ISO_8859_1);
                RecoverResult cleared = hg.recover().call();
                assertThat(cleared.markerKept()).isFalse();
                assertThat(cleared.markerCleared()).isTrue();
                assertThat(marker).doesNotExist();
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
