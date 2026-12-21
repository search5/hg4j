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
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** S03 H-17a: hook output of a query request is not accumulated in the heap either (truncated at 16 MiB with a notice; the hook writes 600 MiB under -Xmx256m). */
@Tag("heavy")
class HookOutputBoundHeavyTest {
    private static final String NOTICE = "warning: hook output truncated at 16 MiB\n";

    @Test
    void listkeys_훅이_600MiB_를_써도_16MiB_에서_자른다() throws Exception {
        try (WireFixture f = WireFixture.of("W1-linear", "[hooks]\nlistkeys.big = head -c 629145600 /dev/zero\n")) {
            WireRequest r = WireRequest.of("listkeys", WireRequest.Transport.SSH).arg("namespace", "bookmarks".getBytes(StandardCharsets.US_ASCII));
            try (WireResponse resp = f.server().execute(r)) {
                resp.writeTo(new ByteArrayOutputStream());
                byte[] out = resp.trailingDiagnostic();
                assertThat(out.length).isEqualTo((16 << 20) + NOTICE.length());
                assertThat(new String(out, 16 << 20, NOTICE.length(), StandardCharsets.US_ASCII)).isEqualTo(NOTICE);
            }
        }
    }

    /** Other query hooks besides listkeys (preoutgoing, outgoing) have the same limit. */
    @Test
    void getbundle_의_preoutgoing_과_outgoing_훅_출력도_자른다() throws Exception {
        try (WireFixture f = WireFixture.of("W1-linear",
                "[hooks]\npreoutgoing.big = head -c 314572800 /dev/zero\noutgoing.big = head -c 314572800 /dev/zero\n")) {
            String heads = new String(f.call(WireRequest.Transport.SSH, "heads").data(), StandardCharsets.US_ASCII).trim();
            WireRequest r = WireRequest.of("getbundle", WireRequest.Transport.SSH).arg("heads", heads.getBytes(StandardCharsets.US_ASCII))
                    .arg("bundlecaps", "HG20,bundle2=HG20%0Achangegroup%3D01%2C02".getBytes(StandardCharsets.US_ASCII));
            try (WireResponse resp = f.server().execute(r)) {
                Count body = new Count();
                resp.writeTo(body);
                Count diag = new Count();
                resp.writeDiagnostic(diag);
                resp.writeTrailingDiagnostic(diag);
                assertThat(body.bytes).isPositive();
                assertThat(diag.bytes).isBetween(1L << 20, 2L * ((16 << 20) + NOTICE.length()));
            }
        }
    }

    private static final class Count extends java.io.OutputStream {
        long bytes;

        @Override
        public void write(int b) {
            bytes++;
        }

        @Override
        public void write(byte[] b, int off, int len) {
            bytes += len;
        }
    }
}
