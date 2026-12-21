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
package io.github.search5.hg4j.internal.wire;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** The length that {@code fileResponse} sends first always equals the number of content bytes that follow it. */
class FileResponseLengthTest {
    private static long readUvarint(byte[] b, int[] pos) {
        long v = 0;
        int shift = 0;
        while (true) {
            int x = b[pos[0]++] & 0xff;
            v |= (long) (x & 0x7f) << shift;
            if (x < 0x80) {
                return v;
            }
            shift += 7;
        }
    }

    @Test
    void theLengthIsThatOfTheOpenFileEvenWhenTheFileGrowsAfterTheLengthIsSent() throws Exception {
        Path dir = SafeFiles.newTempDir("fileresp-");
        try {
            Path f = dir.resolve("b");
            byte[] original = new byte[300];
            java.util.Arrays.fill(original, (byte) 'a');
            Files.write(f, original);
            ByteArrayOutputStream sink = new ByteArrayOutputStream();
            boolean[] grown = {false};
            OutputStream out = new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    write(new byte[] {(byte) b}, 0, 1);
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    sink.write(b, off, len);
                    if (!grown[0]) {
                        grown[0] = true; // after the length was sent, the file is appended to
                        Files.write(f, new byte[500], StandardOpenOption.APPEND);
                    }
                }
            };
            try (WireResponse r = BundleCommands.fileResponse(WireResponse.Kind.STREAM, f, true)) {
                r.writeTo(out);
            }
            byte[] all = sink.toByteArray();
            int[] pos = {0};
            long length = readUvarint(all, pos);
            assertThat(all.length - pos[0]).as("content bytes after the length").isEqualTo(length);
            assertThat(length).isEqualTo(300);
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void aFileWithoutALengthIsSentWhole() throws Exception {
        Path dir = SafeFiles.newTempDir("fileresp-");
        try {
            Path f = dir.resolve("b");
            byte[] data = new byte[200_000];
            new java.util.Random(1).nextBytes(data);
            Files.write(f, data);
            ByteArrayOutputStream sink = new ByteArrayOutputStream();
            try (WireResponse r = BundleCommands.fileResponse(WireResponse.Kind.STREAM, f, false)) {
                r.writeTo(sink);
            }
            assertThat(sink.toByteArray()).isEqualTo(data);
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
