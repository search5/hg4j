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

import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * The SSH path for a 1 GiB object (S09 Q-1, V15; JVM {@code -Xmx256m}): the largefile commands {@code putlfile}, {@code
 * statlfile} and {@code getlfile} stream the object without gathering it on the heap. An upload that ends with a wrong
 * hash is not stored and leaves no temporary file, and {@code statlfile} of a corrupted object answers {@code 2} (S09
 * D-13). The input is a pseudo-random sequence, so the test itself does not hold it on the heap either.
 */
@Tag("heavy")
class S09SshGiBHeavyTest {
    private static final long SIZE = 1L << 30;
    private static final long CHUNK = 1L << 20;

    /** Pseudo-random bytes (the same seed gives the same bytes). */
    private static final class Gen extends InputStream {
        private final long size;
        private final boolean flipLast;
        private long sent;
        private long x = 88172645463325252L;

        Gen(long size, boolean flipLast) {
            this.size = size;
            this.flipLast = flipLast;
        }

        @Override
        public int read() {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) {
            if (sent >= size) {
                return -1;
            }
            int n = (int) Math.min(len, size - sent);
            for (int i = 0; i < n; i++) {
                x ^= x << 13;
                x ^= x >>> 7;
                x ^= x << 17;
                b[off + i] = (byte) x;
            }
            sent += n;
            if (flipLast && sent == size) {
                b[off + n - 1] ^= (byte) 0xff;
            }
            return n;
        }
    }

    /** Input of an SSH putlfile session: the command lines, 1 MiB chunks, and an end marker. */
    private static final class PutSession extends InputStream {
        private final InputStream head;
        private final Gen data;
        private byte[] frame = new byte[0];
        private int pos;
        private long left;
        private boolean tailDone;

        PutSession(String sha, long size, boolean flipLast) {
            this.head = new java.io.ByteArrayInputStream(("putlfile\nsha 40\n" + sha).getBytes(StandardCharsets.ISO_8859_1));
            this.data = new Gen(size, flipLast);
            this.left = size;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int h = head.read(b, off, len);
            if (h > 0) {
                return h;
            }
            if (pos >= frame.length) {
                if (left > 0) {
                    int n = (int) Math.min(CHUNK, left);
                    byte[] prefix = (n + "\n").getBytes(StandardCharsets.ISO_8859_1);
                    frame = new byte[prefix.length + n];
                    System.arraycopy(prefix, 0, frame, 0, prefix.length);
                    int got = 0;
                    while (got < n) {
                        got += data.read(frame, prefix.length + got, n - got);
                    }
                    left -= n;
                    pos = 0;
                } else if (!tailDone) {
                    frame = "0\n".getBytes(StandardCharsets.ISO_8859_1);
                    pos = 0;
                    tailDone = true;
                } else {
                    return -1;
                }
            }
            int n = Math.min(len, frame.length - pos);
            System.arraycopy(frame, pos, b, off, n);
            pos += n;
            return n;
        }
    }

    /** A small output that keeps the whole response (getlfile uses {@link Sha1Sink} instead). */
    private static final class Capture extends OutputStream {
        final java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();

        @Override
        public void write(int b) {
            bytes.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) {
            bytes.write(b, off, len);
        }

        String text() {
            return bytes.toString(StandardCharsets.ISO_8859_1);
        }
    }

    /** An output that SHA-1 hashes the bytes after the {@code <length>\n} header. */
    private static final class Sha1Sink extends OutputStream {
        private final MessageDigest md;
        private boolean body;
        private final StringBuilder header = new StringBuilder();
        long length;

        Sha1Sink() throws Exception {
            md = MessageDigest.getInstance("SHA-1");
        }

        @Override
        public void write(int b) {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) {
            int i = off;
            while (!body && i < off + len) {
                if (b[i] == '\n') {
                    body = true;
                } else {
                    header.append((char) b[i]);
                }
                i++;
            }
            md.update(b, i, off + len - i);
            length += off + len - i;
        }

        String hex() {
            return HexFormat.of().formatHex(md.digest());
        }

        String header() {
            return header.toString();
        }
    }

    private static void serve(Path repo, InputStream in, OutputStream out) throws Exception {
        try (Hg hg = Hg.open(repo, OpenOptions.defaults())) {
            HgSshServer.builder(hg, HgServerPolicy.builder().hooks(HgHooks.builder().build()).build()).build().handle(in, out, null, false);
        }
    }

    private static String sha1Of(InputStream in) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        byte[] buf = new byte[1 << 16];
        int n;
        while ((n = in.read(buf)) >= 0) {
            md.update(buf, 0, n);
        }
        return HexFormat.of().formatHex(md.digest());
    }

    private static long leftovers(Path dir) throws IOException {
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> !p.getFileName().toString().matches("[0-9a-f]{40}")).count();
        }
    }

    /** An input that delivers only the first {@code limit} bytes and then ends (a connection cut during the upload). */
    private static InputStream cut(InputStream in, long limit) {
        return new java.io.FilterInputStream(in) {
            private long left = limit;

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                if (left <= 0) {
                    return -1;
                }
                int n = super.read(b, off, (int) Math.min(len, left));
                left -= Math.max(n, 0);
                return n;
            }

            @Override
            public int read() throws IOException {
                byte[] one = new byte[1];
                return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
            }
        };
    }

    /** If a 1 GiB putlfile is cut halfway, neither the object nor a temporary file remains. */
    @Test
    void anInterruptedGiBPutlfileOverSshLeavesNothing() throws Exception {
        Path tmp = SafeFiles.newTempDir("s09-ssh-cut-");
        try {
            Path repo = tmp.resolve("r");
            Files.createDirectories(repo.resolve(".hg/store"));
            Files.writeString(repo.resolve(".hg/requires"), "revlogv1\nstore\nfncache\ndotencode\n", StandardCharsets.UTF_8);
            Files.writeString(repo.resolve(".hg/hgrc"), "[extensions]\nlargefiles =\n", StandardCharsets.UTF_8);
            String sha = sha1Of(new Gen(SIZE, false));
            Path dir = repo.resolve(".hg/largefiles");
            Capture out = new Capture();
            serve(repo, cut(new PutSession(sha, SIZE, false), SIZE / 2), out);
            assertThat(out.text()).as("성공 답이 없다").doesNotEndWith("1\n0");
            assertThat(Files.exists(dir.resolve(sha))).isFalse();
            assertThat(Files.isDirectory(dir) ? leftovers(dir) : 0).isZero();
        } finally {
            SafeFiles.deleteTree(tmp);
        }
    }

    @Test
    void oneGiBLargefileOverSshIsPutStatedAndReadInSmallHeap() throws Exception {
        Path tmp = SafeFiles.newTempDir("s09-ssh-gib-");
        try {
            Path repo = tmp.resolve("r");
            Files.createDirectories(repo.resolve(".hg/store"));
            Files.writeString(repo.resolve(".hg/requires"), "revlogv1\nstore\nfncache\ndotencode\n", StandardCharsets.UTF_8);
            Files.writeString(repo.resolve(".hg/hgrc"), "[extensions]\nlargefiles =\n", StandardCharsets.UTF_8);
            String sha = sha1Of(new Gen(SIZE, false));
            Path dir = repo.resolve(".hg/largefiles");
            Path file = dir.resolve(sha);

            // An upload that ends with the wrong hash: the hash-mismatch answer (1), nothing stored, no temporary file
            // (the putlfile result in the S09 specification).
            Capture bad = new Capture();
            serve(repo, new PutSession(sha, SIZE, true), bad);
            assertThat(bad.text()).isEqualTo("0\n0\n1\n1");
            assertThat(Files.exists(file)).isFalse();
            assertThat(Files.isDirectory(dir) ? leftovers(dir) : 0).isZero();

            // A correct upload.
            Capture ok = new Capture();
            serve(repo, new PutSession(sha, SIZE, false), ok);
            assertThat(ok.text()).isEqualTo("0\n0\n1\n0");
            assertThat(Files.size(file)).isEqualTo(SIZE);
            assertThat(leftovers(dir)).isZero();

            // statlfile: the object exists (the content is streamed to check it, then 0).
            Capture stat = new Capture();
            serve(repo, new java.io.ByteArrayInputStream(("statlfile\nsha 40\n" + sha).getBytes(StandardCharsets.ISO_8859_1)), stat);
            assertThat(stat.text()).isEqualTo("2\n0\n");

            // getlfile: the length header followed by the content.
            Sha1Sink got = new Sha1Sink();
            serve(repo, new java.io.ByteArrayInputStream(("getlfile\nsha 40\n" + sha).getBytes(StandardCharsets.ISO_8859_1)), got);
            assertThat(got.header()).isEqualTo(Long.toString(SIZE));
            assertThat(got.length).isEqualTo(SIZE);
            assertThat(got.hex()).isEqualTo(sha);

            // Corruption: if the last byte alone differs, statlfile answers 2 (D-13).
            try (RandomAccessFile f = new RandomAccessFile(file.toFile(), "rw")) {
                f.seek(SIZE - 1);
                int last = f.read();
                f.seek(SIZE - 1);
                f.write(last ^ 0xff);
            }
            Capture corrupt = new Capture();
            serve(repo, new java.io.ByteArrayInputStream(("statlfile\nsha 40\n" + sha).getBytes(StandardCharsets.ISO_8859_1)), corrupt);
            assertThat(corrupt.text()).isEqualTo("2\n2\n");
        } finally {
            SafeFiles.deleteTree(tmp);
        }
    }
}
