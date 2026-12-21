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

import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.query.ArchiveFormat;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * S11 section 2 default sentence and the closing sentence of 3.1 (read hardening R3b3-25, contradiction candidate C4): an archive
 * with no revision given, or one that resolves to the null node, is rejected like real hg with
 * {@code no working directory: please specify a revision} (USAGE) and leaves nothing in the destination (with hg 7.2, {@code -r null}
 * and a null working copy parent both gave the same abort: tar, tgz, zip, files).
 */
class S11ArchiveNullRevisionTest {
    @Test
    void archiveOfTheNullRevisionIsRefusedAndLeavesNothing() throws Exception {
        Path root = Vectors.bundle("S11", "repos.tar.xz").freshCopy("basic");
        Path work = SafeFiles.newTempDir("anull");
        try (Hg hg = Hg.open(root.resolve("basic"))) {
            for (ArchiveFormat f : new ArchiveFormat[] {ArchiveFormat.TAR, ArchiveFormat.TGZ, ArchiveFormat.ZIP, ArchiveFormat.FILES}) {
                Path out = work.resolve("o-" + f.name());
                for (RevisionSelector sel : new RevisionSelector[] {new RevisionSelector.NullRevision(), new RevisionSelector.Any("null"),
                    new RevisionSelector.WorkingParent(), null}) {
                    assertThatThrownBy(() -> {
                        ArchiveCommand c = hg.archive().setFormat(f).setDestination(out);
                        if (sel != null) {
                            c.setRevision(sel);
                        }
                        c.call();
                    }).isInstanceOfSatisfying(HgRejectedException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.USAGE));
                    assertThat(out).doesNotExist();
                }
            }
        } finally {
            SafeFiles.deleteTree(root);
            SafeFiles.deleteTree(work);
        }
    }
}
