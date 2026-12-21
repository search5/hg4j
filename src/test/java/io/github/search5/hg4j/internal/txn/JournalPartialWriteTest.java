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
package io.github.search5.hg4j.internal.txn;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S02 A-84: when only part of a line is written (disk full), the journal is cut back to the previous line boundary. */
class JournalPartialWriteTest {
    @Test
    void aPartiallyWrittenLineIsCutOff() throws Exception {
        Path d = SafeFiles.newTempDir("b1a-a84");
        try {
            Path journal = d.resolve("journal");
            Files.writeString(journal, "data/a.i\0" + "67\n");
            OutputStream full = new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    throw new IOException("No space left on device");
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    Files.write(journal, java.util.Arrays.copyOfRange(b, off, off + len - 2), StandardOpenOption.APPEND);
                    throw new IOException("No space left on device");
                }
            };
            assertThatThrownBy(() -> JournalFiles.appendLine(full, journal, "data/f.i".getBytes(StandardCharsets.US_ASCII),
                    "67".getBytes(StandardCharsets.US_ASCII))).isInstanceOf(IOException.class);
            assertThat(Files.readString(journal)).isEqualTo("data/a.i\0" + "67\n");
        } finally {
            SafeFiles.deleteTree(d);
        }
    }
}
