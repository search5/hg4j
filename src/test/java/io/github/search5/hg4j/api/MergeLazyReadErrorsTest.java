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

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgInternalException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import java.io.IOException;
import org.junit.jupiter.api.Test;

/** S13 O-11b: the lazy content reads of a merge result map an I/O error to IO and any other unexpected failure to the internal exception. */
class MergeLazyReadErrorsTest {
    private static final IOException IO = new IOException("disk");
    private static final IllegalStateException BUG = new IllegalStateException("bug");

    @Test
    void conflictedFileRead() throws Exception {
        assertThat(MergeCommands.openConflicted(() -> new byte[] {1}).readAllBytes()).containsExactly(1);
        assertThatThrownBy(() -> MergeCommands.openConflicted(() -> {
            throw IO;
        })).isInstanceOfSatisfying(HgRepositoryException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.IO));
        assertThatThrownBy(() -> MergeCommands.openConflicted(() -> {
            throw BUG;
        })).isInstanceOfSatisfying(HgInternalException.class, e -> assertThat(e.getCause()).isSameAs(BUG));
    }

    @Test
    void mergedFileRead() throws Exception {
        assertThat(MergeCommands.openMerged(() -> new byte[] {2}).readAllBytes()).containsExactly(2);
        assertThatThrownBy(() -> MergeCommands.openMerged(() -> {
            throw IO;
        })).isInstanceOfSatisfying(HgRepositoryException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.IO));
        assertThatThrownBy(() -> MergeCommands.openMerged(() -> {
            throw BUG;
        })).isInstanceOfSatisfying(HgInternalException.class, e -> assertThat(e.getCause()).isSameAs(BUG));
    }
}
