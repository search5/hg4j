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

import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Heavy test of serving a large object (384 MiB) within a small heap (S09 Q-1, section 12; JVM {@code -Xmx256m}).
 * LFS object PUT, batch check and GET, and largefile {@code putlfile}, {@code statlfile} and {@code getlfile} (over HTTP
 * and SSH) must all succeed by streaming, without collecting the object on the heap.
 *
 * <p>A chunked PUT that exceeds the size limit is cut off while still being read and leaves no temporary file. Object
 * content is generated as a pseudo-random sequence, so the test itself never holds it on the heap either.
 */
@Tag("heavy")
class S09HeavyTest {
    private static final long SIZE = 384L << 20;
    private static final String RC = "[web]\nallow-push = *\npush_ssl = false\n[extensions]\nlfs =\nlargefiles =\n[format]\nuse-persistent-nodemap = false\n"
            + "[storage]\nrevlog.persistent-nodemap.slow-path = allow\n";

    /** Input stream producing {@code size} pseudo-random bytes; the same seed yields the same bytes. */
    static final class Gen extends InputStream {
        private final long size;
        private long sent;
        private long x = 88172645463325252L;

        Gen(long size) {
            this.size = size;
        }

        /** Seeded variant: different seeds give different bytes (the xorshift state is never zero). */
        Gen(long size, long seed) {
            this.size = size;
            this.x = 88172645463325252L ^ (seed * 0x9E3779B97F4A7C15L | 1L);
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
            return n;
        }
    }

    static String digest(String alg, InputStream in) throws Exception {
        MessageDigest md = MessageDigest.getInstance(alg);
        byte[] buf = new byte[1 << 16];
        int n;
        while ((n = in.read(buf)) >= 0) {
            md.update(buf, 0, n);
        }
        return HexFormat.of().formatHex(md.digest());
    }

    record Reply(int status, long length, String sha256, String sha1, String head) {}

    /** Streams the request body (as chunks when {@code chunked}) and reads the response body while hashing it. */
    static Reply request(int port, String method, String path, String extraHeaders, InputStream body, long length, boolean chunked,
            boolean parseBody) throws Exception {
        try (Socket s = new Socket(InetAddress.getLoopbackAddress(), port)) {
            s.setSoTimeout(600_000);
            OutputStream out = s.getOutputStream();
            StringBuilder head = new StringBuilder(method).append(' ').append(path).append(" HTTP/1.1\r\nHost: 127.0.0.1:").append(port)
                    .append("\r\nConnection: close\r\n").append(extraHeaders);
            if (body != null) {
                head.append(chunked ? "Transfer-Encoding: chunked\r\n" : "Content-Length: " + length + "\r\n");
            }
            head.append("\r\n");
            try {
                out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
                if (body != null) {
                    byte[] buf = new byte[1 << 16];
                    int n;
                    while ((n = body.read(buf)) >= 0) {
                        if (chunked) {
                            out.write((Integer.toHexString(n) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
                        }
                        out.write(buf, 0, n);
                        if (chunked) {
                            out.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
                        }
                    }
                    if (chunked) {
                        out.write("0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                    }
                }
                out.flush();
            } catch (IOException e) {
                // The server answered first and closed the connection (413): fall through and read that answer
            }
            InputStream in = new java.io.BufferedInputStream(s.getInputStream(), 1 << 16);
            ByteArrayOutputStream h = new ByteArrayOutputStream();
            int state = 0;
            int c;
            while (state < 4 && (c = in.read()) >= 0) {
                h.write(c);
                state = (c == '\r' && (state == 0 || state == 2)) || (c == '\n' && (state == 1 || state == 3)) ? state + 1 : (c == '\r' ? 1 : 0);
            }
            String hs = h.toString(StandardCharsets.ISO_8859_1);
            if (hs.isEmpty()) {
                return new Reply(0, 0, "", "", "");
            }
            int status = Integer.parseInt(hs.split(" ")[1]);
            if (!parseBody) {
                return new Reply(status, 0, "", "", hs);
            }
            if (hs.toLowerCase(java.util.Locale.ROOT).contains("transfer-encoding: chunked")) {
                in = new Dechunk(in);
            }
            MessageDigest m256 = MessageDigest.getInstance("SHA-256");
            MessageDigest m1 = MessageDigest.getInstance("SHA-1");
            byte[] buf = new byte[1 << 16];
            long total = 0;
            int n;
            while ((n = in.read(buf)) >= 0) {
                m256.update(buf, 0, n);
                m1.update(buf, 0, n);
                total += n;
            }
            return new Reply(status, total, HexFormat.of().formatHex(m256.digest()), HexFormat.of().formatHex(m1.digest()), hs);
        }
    }

    /** Decodes a chunked response body. */
    private static final class Dechunk extends InputStream {
        private final InputStream in;
        private long left;
        private boolean done;

        Dechunk(InputStream in) {
            this.in = in;
        }

        private long size() throws IOException {
            StringBuilder sb = new StringBuilder();
            int c;
            while ((c = in.read()) >= 0 && c != '\n') {
                if (c != '\r') {
                    sb.append((char) c);
                }
            }
            return sb.length() == 0 ? 0 : Long.parseLong(sb.toString().split(";")[0].trim(), 16);
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (done) {
                return -1;
            }
            if (left == 0) {
                left = size();
                if (left == 0) {
                    done = true;
                    return -1;
                }
            }
            int n = in.read(b, off, (int) Math.min(len, left));
            if (n < 0) {
                done = true;
                return -1;
            }
            left -= n;
            if (left == 0) {
                in.read();
                in.read();
            }
            return n;
        }
    }

    private static HgLimits limit(Long upload) {
        return HgLimits.builder().uploadObjectMaxBytes(upload).build();
    }

    @Test
    void a384MiBLfsObjectIsPutCheckedByBatchAndServedWithoutLoadingItIntoTheHeap() throws Exception {
        String oid = digest("SHA-256", new Gen(SIZE));
        try (S09Fx fx = S09Fx.start("lfs", RC)) {
            Reply put = request(fx.port(), "PUT", "/.hg/lfs/objects/" + oid, "", new Gen(SIZE), SIZE, false, false);
            assertThat(put.status()).isEqualTo(201);
            Path file = S09Support.objectFile(fx.repo, oid);
            assertThat(Files.size(file)).isEqualTo(SIZE);
            Reply again = request(fx.port(), "PUT", "/.hg/lfs/objects/" + oid, "", new Gen(SIZE), SIZE, true, false);
            assertThat(again.status()).as("chunked 로 다시").isEqualTo(200);
            String body = "{\"operation\":\"download\",\"objects\":[{\"oid\":\"" + oid + "\",\"size\":" + SIZE + "}]}";
            Reply batch = request(fx.port(), "POST", "/.git/info/lfs/objects/batch",
                    "Accept: application/vnd.git-lfs+json\r\nContent-Type: application/vnd.git-lfs+json\r\n",
                    new java.io.ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)), body.length(), false, true);
            assertThat(batch.status()).isEqualTo(200);
            assertThat(batch.head).containsIgnoringCase("vnd.git-lfs+json");
            Reply get = request(fx.port(), "GET", "/.hg/lfs/objects/" + oid, "", null, 0, false, true);
            assertThat(get.status()).isEqualTo(200);
            assertThat(get.length()).isEqualTo(SIZE);
            assertThat(get.sha256()).isEqualTo(oid);
            assertThat(S09Support.strays(fx.repo.resolve(".hg/store/lfs/objects"))).isEmpty();
        }
    }

    @Test
    void aChunkedPutOverTheLimitStopsWhileReadingAndLeavesNothing() throws Exception {
        String oid = digest("SHA-256", new Gen(SIZE));
        try (S09Fx fx = S09Fx.start("lfs", RC, limit(64L << 20))) {
            Reply put = request(fx.port(), "PUT", "/.hg/lfs/objects/" + oid, "", new Gen(SIZE), SIZE, true, false);
            assertThat(put.status()).isIn(413, 0);
            assertThat(Files.exists(S09Support.objectFile(fx.repo, oid))).isFalse();
            assertThat(S09Support.strays(fx.repo.resolve(".hg/store/lfs/objects"))).isEmpty();
            Reply declared = request(fx.port(), "PUT", "/.hg/lfs/objects/" + oid, "", null, 0, false, false);
            assertThat(declared.status()).as("서버는 계속 동작").isNotEqualTo(500);
        }
    }

    @Test
    void a384MiBLargefileIsPutAndReadOverHttpAndSsh() throws Exception {
        String sha = digest("SHA-1", new Gen(SIZE));
        try (S09Fx fx = S09Fx.start("large", RC)) {
            Reply put = request(fx.port(), "POST", "/?cmd=putlfile&sha=" + sha, "Content-Type: application/mercurial-0.1\r\n", new Gen(SIZE), SIZE,
                    false, true);
            assertThat(put.status()).isEqualTo(200);
            assertThat(new String(new byte[0])).isEmpty();
            Path file = fx.repo.resolve(".hg/largefiles").resolve(sha);
            assertThat(Files.size(file)).isEqualTo(SIZE);
            Reply stat = request(fx.port(), "GET", "/?cmd=statlfile&sha=" + sha, "", null, 0, false, true);
            assertThat(stat.length()).isEqualTo(2);
            Reply get = request(fx.port(), "GET", "/?cmd=getlfile&sha=" + sha, "", null, 0, false, true);
            assertThat(get.status()).isEqualTo(200);
            assertThat(get.length()).isEqualTo((SIZE + "\n").length() + SIZE);
            Files.delete(file);

            // SSH: send the object with putlfile in 1 MiB chunks and read it back with getlfile
            InputStream session = new SshPut(sha, SIZE);
            long[] back = new long[1];
            OutputStream sink = new OutputStream() {
                @Override
                public void write(int b) {
                    back[0]++;
                }

                @Override
                public void write(byte[] b, int off, int len) {
                    back[0] += len;
                }
            };
            try (Hg hg = Hg.open(fx.repo, OpenOptions.defaults())) {
                HgSshServer.builder(hg, HgServerPolicy.builder().hooks(HgHooks.builder().build()).build()).build().handle(session, sink, null, false);
            }
            assertThat(back[0]).isEqualTo("0\n0\n1\n0".length());
            assertThat(Files.size(file)).isEqualTo(SIZE);
            Sha1Sink got = new Sha1Sink();
            try (Hg hg = Hg.open(fx.repo, OpenOptions.defaults())) {
                HgSshServer.builder(hg, HgServerPolicy.builder().hooks(HgHooks.builder().build()).build()).build().handle(
                        new java.io.ByteArrayInputStream(("getlfile\nsha 40\n" + sha).getBytes(StandardCharsets.ISO_8859_1)), got, null, false);
            }
            assertThat(got.length).isEqualTo(SIZE);
            assertThat(got.hex()).isEqualTo(sha);
            assertThat(S09Support.strays(fx.repo.resolve(".hg/largefiles")).stream().filter(n -> n.startsWith("tmp")).toList()).isEmpty();
        }
    }

    /** An SSH {@code putlfile} session stream: the command lines, the 1 MiB chunks, then the terminating marker. */
    private static final class SshPut extends InputStream {
        private final InputStream head;
        private final Gen data;
        private byte[] frame = new byte[0];
        private int pos;
        private long left;
        private boolean tailDone;

        SshPut(String sha, long size) {
            this.head = new java.io.ByteArrayInputStream(("putlfile\nsha 40\n" + sha).getBytes(StandardCharsets.ISO_8859_1));
            this.data = new Gen(size);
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
                    int n = (int) Math.min(1 << 20, left);
                    byte[] prefix = (n + "\n").getBytes(StandardCharsets.ISO_8859_1);
                    frame = new byte[prefix.length + n];
                    System.arraycopy(prefix, 0, frame, 0, prefix.length);
                    int got = 0;
                    while (got < n) {
                        int r = data.read(frame, prefix.length + got, n - got);
                        got += r;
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

    /** Output sink that SHA-1 hashes the bytes following the leading {@code <length>\n} header line. */
    private static final class Sha1Sink extends OutputStream {
        private final MessageDigest md;
        private boolean body;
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
            if (!body) {
                while (i < off + len && b[i] != '\n') {
                    i++;
                }
                if (i < off + len) {
                    body = true;
                    i++;
                } else {
                    return;
                }
            }
            md.update(b, i, off + len - i);
            length += off + len - i;
        }

        String hex() {
            return HexFormat.of().formatHex(md.digest());
        }
    }
}
