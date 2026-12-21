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

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.api.SignaturesCommand;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.SignatureEntry;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S12 M-1, M-5: reads a large {@code .hgsigs} (a committed revision) with {@code -Xmx256m} and appends a signing commit to it (including an end without a trailing newline). */
@Tag("heavy")
class S12BigSigsHeavyTest {
    private static final HgUser USER = new HgUser("t <t@example.test>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    /** Builds lines of the form {@code <40 hex characters> 0 AAAAAAAA} up to {@code size} bytes, with no newline on the last line. */
    private static FileContent lines(long size) {
        return () -> new InputStream() {
            private long pos;
            private long line = -1;
            private byte[] cur = new byte[0];
            private int at;

            @Override
            public int read() {
                byte[] one = new byte[1];
                return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (pos >= size) {
                    return -1;
                }
                int n = 0;
                while (n < len && pos < size) {
                    if (at >= cur.length) {
                        line++;
                        cur = String.format("%040x 0 AAAAAAAA\n", line + 1).getBytes(StandardCharsets.US_ASCII);
                        at = 0;
                    }
                    int c = Math.min(Math.min(len - n, cur.length - at), (int) Math.min(Integer.MAX_VALUE, size - pos));
                    System.arraycopy(cur, at, b, off + n, c);
                    at += c;
                    n += c;
                    pos += c;
                }
                return n;
            }
        };
    }

    @Test
    void bigCommittedHgsigsIsReadAndSignedByStreaming() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("sbig");
        OpenOptions opts = OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
        long size = 160L << 20;
        try {
            body(work, opts, size);
        } catch (Throwable t) {
            java.io.StringWriter w = new java.io.StringWriter();
            t.printStackTrace(new java.io.PrintWriter(w));
            Files.writeString(Path.of(System.getProperty("user.dir"), "build", "s12-big.err"), w.toString());
            throw t;
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static void body(Path work, OpenOptions opts, long size) throws Exception {
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(opts).call()) {
            var base = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("base").setDate(WHEN)
                    .addChange(new FileChange.Put("a", FileContent.of("a\n".getBytes(StandardCharsets.US_ASCII)), null)).call();
            var big = hg.commit().setParent(new ParentSpec.Node(base.node())).setUser(USER).setMessage("sigs").setDate(WHEN)
                    .addChange(new FileChange.Put(".hgsigs", lines(size), null)).call();
            byte[] canned = KeyForge.sign(KeyForge.ring("c <c@example.test>", KeyForge.Sub.NONE).signing(), 0, new byte[41]);
            var signed = hg.sign().setParent(new ParentSpec.Node(big.node())).setTargets(List.of(base.node())).setUser(USER)
                    .setDate(WHEN).setSignatures(List.of(canned)).call();
            assertThat(signed.node()).isNotNull();
            // new .hgsigs = old content + newline + new line
            Path out = work.resolve("sigs.out");
            Process p = new ProcessBuilder("/usr/bin/hg", "--cwd", work.resolve("r").toString(), "cat", "-r", signed.node().toHex(), ".hgsigs")
                    .redirectOutput(out.toFile()).redirectErrorStream(true).start();
            int rc = p.waitFor();
            byte[] head = new byte[400];
            try (InputStream in = Files.newInputStream(out)) {
                int n = in.read(head);
                assertThat(rc).as(new String(head, 0, Math.max(n, 0), StandardCharsets.ISO_8859_1)).isZero();
            }
            long expected = size + 1 + (base.node().toHex() + " 0 " + SigLab.b64(canned) + "\n").length();
            assertThat(Files.size(out)).isEqualTo(expected);
            Files.delete(out);
            long count = 0;
            long last = 0;
            try (var c = hg.signatures().setListing(SignaturesCommand.Listing.ALL_ENTRIES).setNow(Instant.ofEpochSecond(1700000000))
                    .setKeys(List.of()).call()) {
                for (SignatureEntry e : c) {
                    count++;
                    last = e.line();
                }
            }
            assertThat(last).isEqualTo(count);
            assertThat(count).isGreaterThan(size / 60);
        }
    }

}
