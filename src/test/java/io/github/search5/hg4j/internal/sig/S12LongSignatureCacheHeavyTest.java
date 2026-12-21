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
package io.github.search5.hg4j.internal.sig;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.api.SignaturesCommand;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.SignatureEntry;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Base64;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** S12 M-1, M-3: even with many distinct long signature lines, the list that reuses verdicts does not fill the heap ({@code -Xmx256m}, margin 128m). */
@Tag("heavy")
@Tag("heavyMargin")
class S12LongSignatureCacheHeavyTest {
    @Test
    void manyDistinctLongSignatureLinesAreReadWithinTheHeapLimit() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        try (SigLab lab = new SigLab()) {
            int count = 6000;
            byte[] sig = new byte[47_000]; // long bytes that are not a signature packet (the top bit of the first byte is set, so it looks like a packet header)
            sig[0] = (byte) 0xC0;
            try (OutputStream out = Files.newOutputStream(lab.repo.resolve(".hg/localsigs"))) {
                for (int i = 0; i < count; i++) {
                    sig[1] = (byte) (i >>> 8);
                    sig[2] = (byte) i;
                    out.write((lab.node0 + " 0 ").getBytes(StandardCharsets.US_ASCII));
                    out.write(Base64.getEncoder().encode(sig));
                    out.write('\n');
                }
            }

            int read = 0;
            try (Hg hg = Hg.open(lab.repo);
                    var c = hg.signatures().setListing(SignaturesCommand.Listing.ALL_ENTRIES).call()) {
                for (SignatureEntry e : (Iterable<SignatureEntry>) c::iterator) {
                    assertThat(e.status()).isEqualTo(SignatureEntry.Status.BAD_LINE);
                    read++;
                }
            }

            assertThat(read).isEqualTo(count);
        }
    }
}
