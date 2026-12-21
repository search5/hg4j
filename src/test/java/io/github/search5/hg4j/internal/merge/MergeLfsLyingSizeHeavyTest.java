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
package io.github.search5.hg4j.internal.merge;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.errors.HgErrorKind;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** S16 L-1: when the {@code size} of an LFS pointer read by merge is false, the merge is rejected without reserving heap for that size (-Xmx256m). */
@Tag("heavy")
class MergeLfsLyingSizeHeavyTest {
    private static final String OID = "a".repeat(64);

    @TempDir
    Path dir;

    private static byte[] pointer(long size) {
        return ("version https://git-lfs.github.com/spec/v1\noid sha256:" + OID + "\nsize " + size + "\n")
                .getBytes(StandardCharsets.US_ASCII);
    }

    private Path object(long length) throws Exception {
        Path file = Files.createDirectories(dir.resolve(OID.substring(0, 2))).resolve(OID.substring(2));
        try (RandomAccessFile f = new RandomAccessFile(file.toFile(), "rw")) {
            f.setLength(length);
        }
        return file;
    }

    private void refused(long claimed, HgErrorKind kind) {
        assertThatThrownBy(() -> LfsObjectAccess.local(dir).read("t.bin", pointer(claimed)))
                .isInstanceOfSatisfying(MergeModel.Refused.class,
                        r -> org.assertj.core.api.Assertions.assertThat(r.kind()).isEqualTo(kind));
    }

    @Test
    void aClaimMuchLargerThanTheObject() throws Exception {
        object(10);
        refused(2_000_000_000L, HgErrorKind.LFS_MISSING);
        refused(999_999_999_999L, HgErrorKind.TOO_LARGE);
    }

    @Test
    void aClaimMuchSmallerThanTheObject() throws Exception {
        object(600L << 20);
        refused(1, HgErrorKind.LFS_MISSING);
    }
}
