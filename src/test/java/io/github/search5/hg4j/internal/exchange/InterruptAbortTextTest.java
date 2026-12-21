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

import io.github.search5.hg4j.internal.exchange.Bundle2Writer.Compression;
import io.github.search5.hg4j.internal.store.RepoLayout;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * S04 E-84: when a send failure interrupts the stream with an {@code error:abort} part, its message starts with {@code unexpected error: <cause>}. The cause
 * does not carry server internals such as paths or exception texts (S05 W-3). S04 E-86: values longer than 255 bytes are cut at a UTF-8 character boundary, never inside a character.
 */
class InterruptAbortTextTest {
    private static final String SECRET = "/srv/secret/path";
    private static Path repos;

    @BeforeAll
    static void setUp() throws IOException {
        repos = Vectors.bundle("S04", "repos.tar.xz").freshCopy("plain");
    }

    @AfterAll
    static void tearDown() throws IOException {
        SafeFiles.deleteTree(repos);
    }

    /** Lets the first {@code okWrites} writes through, then fails exactly once. */
    private static final class FailOnce extends OutputStream {
        private final ByteArrayOutputStream sink = new ByteArrayOutputStream();
        private final int okWrites;
        private int n;
        private boolean failed;

        FailOnce(int okWrites) {
            this.okWrites = okWrites;
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if (!failed && ++n > okWrites) {
                failed = true;
                throw new IOException(SECRET);
            }
            sink.write(b, off, len);
        }
    }

    private static String text(ByteArrayOutputStream b) {
        return new String(b.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    @Test
    void getbundleInterruptTextStartsWithUnexpectedErrorAndLeaksNothing() throws Exception {
        RepoLayout layout = RepoLayout.open(repos.resolve("plain"));
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        ByteArrayOutputStream raw = bo;
        assertThatThrownBy(() -> BundleMaker.writeGetbundle(layout, List.of(), node -> 1, 2, true, w -> {
            throw new IOException(SECRET);
        }, w -> { }, raw)).isInstanceOf(IOException.class);
        String s = text(bo);
        assertThat(s).contains("error:abort");
        assertThat(s).contains("unexpected error: ");
        assertThat(s).doesNotContain(SECRET);
    }

    @Test
    void streamCloneInterruptTextStartsWithUnexpectedErrorAndLeaksNothing() throws Exception {
        RepoLayout layout = RepoLayout.open(repos.resolve("plain"));
        // the first few writes succeed and the next one fails; vary the failure point across the stream
        for (int ok = 3; ok < 40; ok++) {
            FailOnce out = new FailOnce(ok);
            try {
                StreamClone.writeBundle(layout, Compression.NONE, out, 0);
            } catch (IOException e) {
                String s = text(out.sink);
                if (!s.contains("error:abort")) {
                    continue;
                }
                assertThat(s).contains("unexpected error: ").doesNotContain(SECRET);
                return;
            }
        }
        throw new AssertionError("no write position produced an interruption");
    }

    @Test
    void overlongValuesAreCutOnAUtf8CharacterBoundary() throws IOException {
        // a two-byte character after 254 bytes: cutting at 255 bytes would split it
        String v = "a".repeat(254) + "é" + "tail";
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try (Bundle2Writer w = Bundle2Writer.create(bo, Compression.NONE)) {
            w.writePart("ERROR:ABORT", List.of(PartParam.mandatory("message", v), PartParam.advisory("hint", "한".repeat(100))),
                    new byte[0]);
            w.finish();
        }
        Part p = BundleReader.open(new java.io.ByteArrayInputStream(bo.toByteArray()), ExchangeLimits.defaults()).raw().nextPart();
        assertThat(new String(p.param("message"), StandardCharsets.UTF_8)).isEqualTo("a".repeat(254));
        byte[] hint = p.param("hint");
        assertThat(hint).hasSize(255); // 85 three-byte characters
        assertThat(new String(hint, StandardCharsets.UTF_8)).isEqualTo("한".repeat(85));
    }

    /** An unpaired surrogate cannot be encoded as UTF-8; it is written as {@code ?} instead of being rejected (S04 E-86). */
    @Test
    void anUnpairedSurrogateBecomesAQuestionMark() {
        assertThat(new String(PartParam.mandatory("message", "a\ud800b\udc00").value(), StandardCharsets.UTF_8)).isEqualTo("a?b?");
    }
}
