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
package io.github.search5.hg4j.internal.exchange;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.util.List;
import java.util.zip.Deflater;
import org.junit.jupiter.api.Test;

/** Whether it was written to the end or failed, the compressor of a gzip bundle2 is released without waiting for GC. */
class Bundle2WriterReleaseTest {
    private static Deflater deflater(Bundle2Writer w) throws Exception {
        Field f = Bundle2Writer.class.getDeclaredField("deflater");
        f.setAccessible(true);
        return (Deflater) f.get(w);
    }

    @Test
    void theCompressorIsEndedAfterASuccessfulBundle() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Bundle2Writer w = Bundle2Writer.create(out, Bundle2Writer.Compression.GZIP);
        w.writePart("output", List.of(), new byte[] {1});
        w.finish();
        w.close();
        Deflater d = deflater(w);
        assertThatThrownBy(d::getBytesRead).isInstanceOf(NullPointerException.class);
        assertThat(out.size()).isPositive();
    }

    @Test
    void theCompressorIsEndedWhenTheTargetFails() throws Exception {
        boolean[] broken = {false};
        OutputStream out = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                if (broken[0]) {
                    throw new IOException("gone");
                }
            }
        };
        Bundle2Writer w = Bundle2Writer.create(out, Bundle2Writer.Compression.GZIP);
        broken[0] = true;
        try {
            w.close();
        } catch (IOException ignored) {
            // closing the target may throw
        }
        Deflater d = deflater(w);
        assertThatThrownBy(d::getBytesRead).isInstanceOf(NullPointerException.class);
    }
}
