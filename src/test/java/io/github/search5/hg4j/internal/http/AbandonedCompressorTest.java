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
package io.github.search5.hg4j.internal.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.internal.wire.WireResponse;
import java.io.IOException;
import java.io.OutputStream;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * S06 T-29d: the compressor is closed when a response is abandoned. An unclosed zstd stream would let its finalizer later write leftover bytes into a response object that the container reuses.
 * The abandoned response must also receive no further bytes, so it never looks like a normally completed response.
 */
class AbandonedCompressorTest {
    @ParameterizedTest
    @CsvSource({"zstd,600000", "zlib,600000", "zstd,10", "zlib,10"})
    void theCompressorIsClosedAndTheReplyStaysCut(String engine, int size) throws Exception {
        AtomicReference<OutputStream> compressor = new AtomicReference<>();
        AtomicReference<StreamReply.Outcome> outcome = new AtomicReference<>();
        WireResponse failing = WireResponse.of(WireResponse.Kind.STREAM, out -> {
            compressor.set(out);
            byte[] chunk = new byte[size];
            new java.util.Random(1).nextBytes(chunk);
            out.write(chunk);
            throw new OutOfMemoryError("injected");
        });
        try (MiniContainer c = new MiniContainer((req, res) -> {
            outcome.set(StreamReply.write(res, failing, new Negotiation.Choice("0.2", engine), -1, 3, false, true, 8192));
            if (outcome.get().failedBeforeCommit()) {
                res.setStatus(500);
            }
        })) {
            RawHttp.Response r = RawHttp.get(c.port(), "/");
            if (size > 8192) {
                assertThat(r.truncated()).isTrue();
            } else {
                assertThat(r.status()).isEqualTo(500);
            }
        }
        assertThatThrownBy(() -> {
            compressor.get().write(new byte[100_000]);
            compressor.get().flush();
        }).isInstanceOfAny(IOException.class, NullPointerException.class, IllegalStateException.class);
    }
}
