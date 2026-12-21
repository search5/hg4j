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
package io.github.search5.hg4j.internal.lfs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S09 L-12, L-59, S11 C-8: object content is verified for length and SHA-256 while it is read, and a mismatch always raises an error at the end of the stream. */
class LfsContentTest {
    private Path tmp;
    private LfsObjectDir dir;

    @BeforeEach
    void setUp() throws IOException {
        tmp = SafeFiles.newTempDir("s09-content-");
        dir = LfsObjectDir.at(tmp.resolve("objs"));
    }

    @AfterEach
    void tearDown() throws IOException {
        SafeFiles.deleteTree(tmp);
    }

    private String store(byte[] data) throws Exception {
        String oid = LfsObjectDirTest.sha256(data);
        dir.put(oid, new ByteArrayInputStream(data), -1, -1);
        return oid;
    }

    @Test
    void readsTheWholeVerifiedContentInAnyChunking() throws Exception {
        byte[] data = new byte[200_000];
        new java.util.Random(3).nextBytes(data);
        String oid = store(data);
        try (InputStream in = LfsContent.open(dir, oid, data.length)) {
            assertThat(in.readAllBytes()).isEqualTo(data);
        }
        try (InputStream in = LfsContent.open(dir, oid, data.length)) {
            int n = 0;
            while (in.read() >= 0) {
                n++;
            }
            assertThat(n).isEqualTo(data.length);
        }
    }

    @Test
    void emptyObject() throws Exception {
        String oid = store(new byte[0]);
        try (InputStream in = LfsContent.open(dir, oid, 0)) {
            assertThat(in.readAllBytes()).isEmpty();
        }
    }

    @Test
    void absentObjectFailsAtOpenWithoutSubstituteContent() {
        assertThatThrownBy(() -> LfsContent.open(dir, "a".repeat(64), 5)).isInstanceOf(NoSuchFileException.class);
    }

    @Test
    void sameLengthDifferentContentFailsAtTheEnd() throws Exception {
        String oid = store(LfsObjectDirTest.b("good content"));
        Files.write(dir.path(oid), LfsObjectDirTest.b("evil content"));
        try (InputStream in = LfsContent.open(dir, oid, 12)) {
            byte[] buf = new byte[64];
            assertThatThrownBy(() -> {
                while (in.read(buf) >= 0) {
                    // Read to the end; the verification error surfaces there
                }
            }).isInstanceOf(IOException.class).hasMessageContaining("does not match");
        }
    }

    @Test
    void shortFileAndLongFileFailAtTheEnd() throws Exception {
        String oid = store(LfsObjectDirTest.b("0123456789"));
        Files.write(dir.path(oid), LfsObjectDirTest.b("01234"));
        try (InputStream in = LfsContent.open(dir, oid, 10)) {
            assertThatThrownBy(in::readAllBytes).isInstanceOf(IOException.class);
        }
        Files.write(dir.path(oid), LfsObjectDirTest.b("0123456789ABCDEF"));
        try (InputStream in = LfsContent.open(dir, oid, 10)) {
            assertThatThrownBy(in::readAllBytes).isInstanceOf(IOException.class);
        }
    }

    @Test
    void unknownLengthOnlyChecksTheHash() throws Exception {
        byte[] data = LfsObjectDirTest.b("no declared length");
        String oid = store(data);
        try (InputStream in = LfsContent.open(dir, oid, -1)) {
            assertThat(in.readAllBytes()).isEqualTo(data);
        }
    }
}
