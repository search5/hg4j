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
package io.github.search5.hg4j.internal.ssh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import org.junit.jupiter.api.Test;

/**
 * S06 T-54, T-57: when reading the body of a two-phase request hits an I/O error on the connection, {@code
 * streamFailed} is set (so that it is rethrown to the caller); a malformed body ({@link SshWire.Violation}) or a normal
 * end does not set it.
 */
class ChunkedBodyStreamFailureTest {
    /** An input stream that returns the given leading bytes and then fails with an I/O error. */
    private static InputStream failingAfter(byte[] head) {
        return new InputStream() {
            private final ByteArrayInputStream in = new ByteArrayInputStream(head);

            @Override
            public int read() throws IOException {
                int b = in.read();
                if (b < 0) {
                    throw new IOException("connection reset");
                }
                return b;
            }
        };
    }

    @Test
    void anIoErrorInsideAChunkMarksTheStreamAsFailed() {
        ChunkedBody body = new ChunkedBody(new SshWire(failingAfter("10\nabc".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1))));
        assertThatThrownBy(() -> body.readAllBytes()).isInstanceOf(IOException.class).isNotInstanceOf(SshWire.Violation.class);
        assertThat(body.streamFailed).isTrue();
    }

    @Test
    void aMalformedBodyIsAViolationAndNotAStreamFailure() {
        ChunkedBody body = new ChunkedBody(new SshWire(new ByteArrayInputStream("x1\nabc".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1))));
        assertThatThrownBy(() -> body.readAllBytes()).isInstanceOf(SshWire.Violation.class);
        assertThat(body.streamFailed).isFalse();
        ChunkedBody cut = new ChunkedBody(new SshWire(new ByteArrayInputStream("5\nab".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1))));
        assertThatThrownBy(() -> cut.readAllBytes()).isInstanceOf(SshWire.Violation.class);
        assertThat(cut.streamFailed).isFalse();
    }

    @Test
    void aCompleteBodyEndsNormally() throws IOException {
        ChunkedBody body = new ChunkedBody(new SshWire(new ByteArrayInputStream("3\nabc2\nde0\n".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1))));
        assertThat(new String(body.readAllBytes(), java.nio.charset.StandardCharsets.ISO_8859_1)).isEqualTo("abcde");
        assertThat(body.streamFailed).isFalse();
    }
}
