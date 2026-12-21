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
package io.github.search5.hg4j.internal.compress;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Decompression bombs and large inputs (S16 Z-7, S04 E-66): they pass under a test heap of {@code -Xmx256m} without memory proportional to the input size. */
@Tag("heavy")
class CompressHeavyTest {
    private static final class Sink extends OutputStream {
        long count;

        @Override
        public void write(int b) {
            count++;
        }

        @Override
        public void write(byte[] b, int off, int len) {
            count += len;
        }
    }

    @Test
    void bzip2BombOf1GiBZerosStreamsWithoutHeap() throws IOException {
        long total = 1L << 30;
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] zeros = new byte[1 << 20];
        try (Bzip2OutputStream out = new Bzip2OutputStream(bo, 9)) {
            for (long i = 0; i < total; i += zeros.length) {
                out.write(zeros);
            }
        }
        assertThat(bo.size()).as("압축 결과는 아주 작다").isLessThan(1 << 20);
        long n = 0;
        byte[] buf = new byte[1 << 16];
        try (InputStream in = new Bzip2InputStream(new ByteArrayInputStream(bo.toByteArray()))) {
            int r;
            while ((r = in.read(buf)) >= 0) {
                n += r;
            }
        }
        assertThat(n).isEqualTo(total);
    }

    @Test
    void bzip2EarlyStopOfBombReadsLittle() throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] zeros = new byte[1 << 20];
        try (Bzip2OutputStream out = new Bzip2OutputStream(bo, 9)) {
            for (int i = 0; i < 400; i++) {
                out.write(zeros);
            }
        }
        try (InputStream in = new Bzip2InputStream(new ByteArrayInputStream(bo.toByteArray()))) {
            assertThat(in.readNBytes(100)).hasSize(100); // decodes only what is needed and stops
        }
    }
}
