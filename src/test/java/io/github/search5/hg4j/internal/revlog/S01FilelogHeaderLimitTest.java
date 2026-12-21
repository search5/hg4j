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
 * S01 F-35 (2026-12-06 SP-i 추가): 메타데이터 머리(`\1\n` 으로 시작해 다음 `\1\n` 까지)가 16 MiB 를 넘으면
 * `filelog metadata header is too long` 으로 거절한다. 끝맺은 머리가 한도를 넘는 경우(`\1\n` 가 17 MiB 뒤에 있음)의 거절을 단언한다.
 * 끝맺지 않은 머리와 끝맺은 머리 모두 `content`, `metadata` 가 같은 오류로 거절한다.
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
