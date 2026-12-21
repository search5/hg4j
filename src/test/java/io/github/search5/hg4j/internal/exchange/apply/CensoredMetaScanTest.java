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
package io.github.search5.hg4j.internal.exchange.apply;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** S04 E-37: on the streaming path for large files, a base text is judged censored by scanning its whole metadata header up to the closing marker, not only its leading part. */
class CensoredMetaScanTest {
    private static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static byte[] head(String before, int fillerLines, String after) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes(ascii("\1\n" + before));
        for (int i = 0; i < fillerLines; i++) {
            o.writeBytes(ascii("copyrev" + i + ": " + "x".repeat(60) + "\n"));
        }
        o.writeBytes(ascii(after + "\1\nbody"));
        return o.toByteArray();
    }

    @Test
    void 머리_끝_표지와_censored_키가_앞_64KiB_밖에_있어도_검열로_판정한다() throws IOException {
        byte[] t = head("", 2000, "censored: tombstone\n"); // the censored key lies beyond 128 KiB
        assertThat(t.length).isGreaterThan(1 << 17);
        assertThat(ReceivedChecks.hasCensoredMeta(new ByteArrayInputStream(t))).isTrue();
        // scanning only the first 64 KiB would miss it and return false
        assertThat(ReceivedChecks.hasCensoredMeta(t, 1 << 16)).isFalse();
        assertThat(ReceivedChecks.hasCensoredMeta(t, t.length)).isTrue();
    }

    @Test
    void 앞부분이_맞고_머리_끝_표지가_멀리_있는_경우도_본다() throws IOException {
        byte[] t = head("censored: a\n", 3000, "");
        assertThat(ReceivedChecks.hasCensoredMeta(new ByteArrayInputStream(t))).isTrue();
    }

    @Test
    void censored_키가_없거나_줄_모양이_틀리면_거짓이다() throws IOException {
        assertThat(ReceivedChecks.hasCensoredMeta(new ByteArrayInputStream(head("", 3000, "copy: a\n")))).isFalse();
        assertThat(ReceivedChecks.hasCensoredMeta(new ByteArrayInputStream(head("", 3000, "censored: a\nbroken\n")))).isFalse();
        assertThat(ReceivedChecks.hasCensoredMeta(new ByteArrayInputStream(ascii("plain text")))).isFalse();
        assertThat(ReceivedChecks.hasCensoredMeta(new ByteArrayInputStream(ascii("\1\ncensored: a\n")))).isFalse(); // no closing marker
        assertThat(ReceivedChecks.hasCensoredMeta(new ByteArrayInputStream(ascii("\1\ncensoredx: a\n\1\n")))).isFalse();
        assertThat(ReceivedChecks.hasCensoredMeta(new ByteArrayInputStream(ascii("\1\n\1\nx")))).isFalse();
        assertThat(ReceivedChecks.hasCensoredMeta(new ByteArrayInputStream(ascii("\1\ncensored: a\n\1\n")))).isTrue();
        assertThat(ReceivedChecks.hasCensoredMeta(new ByteArrayInputStream(ascii("\1\ncensored: a\1\n")))).isTrue(); // the last line has no newline before the closing marker
    }

    /** A very large text with no closing marker is read through without being buffered; the size shows that nothing but the read chunk is accumulated, without needing a {@code -Xmx256m} heavy test. */
    @Test
    void 끝_표지_없는_긴_글도_끝까지_흘려_읽고_거짓이다() throws IOException {
        long total = 300L << 20;
        InputStream in = new InputStream() {
            long pos;

            @Override
            public int read() {
                return read1();
            }

            private int read1() {
                if (pos >= total) {
                    return -1;
                }
                long p = pos++;
                return p == 0 ? 1 : p == 1 ? '\n' : 'a';
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (pos >= total) {
                    return -1;
                }
                int n = (int) Math.min(len, total - pos);
                for (int i = 0; i < n; i++) {
                    b[off + i] = (byte) read1();
                }
                return n;
            }
        };
        assertThat(ReceivedChecks.hasCensoredMeta(in)).isFalse();
    }
}
