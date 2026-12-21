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
package io.github.search5.hg4j.internal.revlog;

import static io.github.search5.hg4j.internal.revlog.TestRevlogWriter.Chunk.ZLIB;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S01 F-35: a metadata header (starting with `\1\n` and running to the next `\1\n`) longer than 16 MiB is rejected with
 * `filelog metadata header is too long`. Asserts the rejection for a terminated header over the limit (the closing `\1\n` sits 17 MiB in).
 * Both an unterminated and a terminated header make `content` and `metadata` fail with the same error.
 */
class S01FilelogHeaderLimitTest {
    private Path dir;

    @BeforeEach
    void setUp() throws IOException {
        dir = SafeFiles.newTempDir("s01hdr-");
    }

    @AfterEach
    void tearDown() throws IOException {
        SafeFiles.deleteTree(dir);
    }

    @Test
    void S01_F_35b_끝맺은_머리가_16_MiB_를_넘어도_거절한다() throws Exception {
        byte[] head = "\1\nk: ".getBytes(StandardCharsets.ISO_8859_1);
        int inner = (16 << 20) + 1024;
        byte[] text = new byte[head.length + inner + 3 + 5];
        System.arraycopy(head, 0, text, 0, head.length);
        Arrays.fill(text, head.length, head.length + inner, (byte) 'x');
        byte[] tail = "\n\1\nbody\n".getBytes(StandardCharsets.ISO_8859_1);
        System.arraycopy(tail, 0, text, head.length + inner, tail.length);
        TestRevlogWriter w = new TestRevlogWriter(false, true);
        w.addFull(text, -1, -1, 0, ZLIB);
        Path idx = dir.resolve("f.i");
        Path dat = dir.resolve("f.d");
        w.write(idx, dat);
        Filelog f = Filelog.of(Revlog.open(idx, dat), false);
        RepoFormatException e = assertThrows(RepoFormatException.class, () -> f.content(0));
        assertThat(e.kind()).isEqualTo(HgErrorKind.CORRUPT);
        assertThat(e.getMessage()).contains("too long");
        assertThrows(RepoFormatException.class, () -> f.metadata(0));
    }
}
