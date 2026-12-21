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

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.Hex;
import vectors.SafeFiles;

/** Reads large inputs (S04 12.3 "big", section 13 E-66, E-70) on a {@code -Xmx256m} test heap without memory that grows with the input size. */
@Tag("heavy")
class ExchangeReaderHeavyTest {
    /** One piece of 1,157,056 bytes (about 1.1 MiB), the size unit of these tests; it is not exactly 1 MiB. */
    private static byte[] pattern(int i) {
        return String.format("%08d line of a big revision\n", i).repeat(36158).getBytes(StandardCharsets.ISO_8859_1);
    }

    private static void frame(OutputStream o, byte[] b) throws IOException {
        for (int i = 0; i < b.length; i += 32768) {
            int n = Math.min(32768, b.length - i);
            o.write(new RawBundles.B().u32(n).bytes(java.util.Arrays.copyOfRange(b, i, i + n)).done());
        }
    }

    /**
     * Writes a gzip-compressed changegroup bundle with one revision per entry of {@code sizes}. Each revision is a single delta against empty text,
     * streamed in units of {@code pattern} pieces (1,157,056 bytes, about 1.1 MiB), so an entry of 384 is about 424 MiB and 64 is about 70.6 MiB.
     * Returns the expected {@code rev} line fields (node, delta length, delta hash) for each revision.
     */
    private static List<String> writeBig(Path file, int[] sizes) throws IOException {
        List<String> want = new ArrayList<>();
        try (OutputStream raw = new BufferedOutputStream(Files.newOutputStream(file), 1 << 16)) {
            raw.write(new RawBundles.B().str("HG20").u32(14).str("Compression=GZ").done());
            Deflater def = new Deflater(1);
            try (DeflaterOutputStream z = new DeflaterOutputStream(raw, def, 1 << 16)) {
                byte[] head = new RawBundles.B().u8(11).str("CHANGEGROUP").u32(0).u8(1).u8(0).u8(7).u8(2).str("version02")
                        .done();
                z.write(new RawBundles.B().u32(head.length).bytes(head).done());
                frame(z, new byte[8]); // empty changelog and manifest sections
                frame(z, new RawBundles.B().u32(7).str("big").done());
                for (int n = 0; n < sizes.length; n++) {
                    long length = 0;
                    for (int i = 0; i < sizes[n]; i++) {
                        length += pattern(n * 100000 + i).length;
                    }
                    byte[] node = MessageDigest.getInstance("SHA-1").digest(("n" + n).getBytes(StandardCharsets.ISO_8859_1));
                    byte[] hdr = new RawBundles.B().bytes(node).bytes(new byte[20]).bytes(new byte[20]).bytes(new byte[20])
                            .bytes(node).done();
                    byte[] hunk = new RawBundles.B().u32(0).u32(0).u32(length).done();
                    frame(z, new RawBundles.B().u32(4 + hdr.length + 12 + length).bytes(hdr).bytes(hunk).done());
                    MessageDigest h = MessageDigest.getInstance("SHA-1");
                    h.update(hunk);
                    for (int i = 0; i < sizes[n]; i++) {
                        byte[] b = pattern(n * 100000 + i);
                        h.update(b);
                        frame(z, b);
                    }
                    want.add(Hex.encode(node) + " " + (length + 12) + " " + Hex.encode(h.digest()));
                }
                frame(z, new byte[8]);
                z.write(new byte[4]); // end of payload
                z.write(new byte[4]); // end of bundle
            }
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        return want;
    }

    /** One revision of 384 pieces (about 424 MiB) and eight of 64 pieces (about 70.6 MiB) are read, and the parsed revisions match the expected ones. */
    @Test
    void gzipBundleOfARevisionOf384PiecesAnd8RevisionsOf64PiecesIsReadWithBoundedHeap() throws Exception {
        Path dir = SafeFiles.newTempDir("s04-big");
        try {
            Path file = dir.resolve("big.hg");
            int[] sizes = {384, 64, 64, 64, 64, 64, 64, 64, 64};
            List<String> want = writeBig(file, sizes);
            try (InputStream in = Files.newInputStream(file)) {
                assertThat(BundleAcceptor.accept(in, ExchangeLimits.defaults())).isEqualTo("ok");
            }
            List<String> got = new ArrayList<>();
            try (InputStream in = Files.newInputStream(file)) {
                for (String l : BundleDumper.dump(in)) {
                    String t = l.trim();
                    if (t.startsWith("rev ")) {
                        String[] f = t.split(" ");
                        got.add(f[1] + " " + f[7] + " " + f[8]);
                    }
                }
            }
            assertThat(got).isEqualTo(want);
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    /** Compresses a 20 MiB {@code output} part plus the end markers into one zstd frame with a 2^wlog window, using the {@code zstd} command. */
    private static byte[] zstdBundleBody(int wlog) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("/usr/bin/zstd", "-q", "-c", "-1", "--zstd=wlog=" + wlog, "--long=" + wlog);
        Process p = pb.start();
        Thread t = new Thread(() -> {
            try (OutputStream o = new BufferedOutputStream(p.getOutputStream(), 1 << 16)) {
                o.write(RawBundles.partHeader("output", 0, 0));
                byte[] one = new byte[1 << 20];
                for (int i = 0; i < one.length; i++) {
                    one[i] = (byte) ("abcdefgh".charAt(i % 8) + (i / 100000));
                }
                for (int i = 0; i < 20; i++) {
                    o.write(RawBundles.chunk(one));
                }
                o.write(new byte[4]); // end of payload
                o.write(new byte[4]); // end of bundle
            } catch (IOException ignored) {
                // the zstd process has exited
            }
        });
        t.start();
        byte[] out = p.getInputStream().readAllBytes();
        t.join();
        p.waitFor(60, TimeUnit.SECONDS);
        return out;
    }

    @Test
    void zstdFrameWith128MiBWindowIsReadAndLargerWindowIsRejected() throws Exception {
        Assumptions.assumeTrue(Files.isExecutable(Path.of("/usr/bin/zstd")));
        for (int wlog : new int[] {27, 28}) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            b.writeBytes(new RawBundles.B().str("HG20").u32(14).str("Compression=ZS").done());
            b.writeBytes(zstdBundleBody(wlog));
            String got = BundleAcceptor.accept(new java.io.ByteArrayInputStream(b.toByteArray()), ExchangeLimits.defaults());
            if (wlog == 27) {
                assertThat(got).as("창 128MiB 는 한도 안").isEqualTo("ok");
            } else {
                assertThat(got).as("창 256MiB 는 한도 밖").startsWith("err format");
            }
        }
    }

    /**
     * Input that actually fills a 128 MiB window (V08, S04 section 13 E-70, section 18 open item 11): a random 100 MiB block written twice
     * compresses the second copy into matches that point 100 MiB back, so the decompressor must use nearly the whole window. If the stream is read to
     * the end on a {@code -Xmx256m} test heap and the content hash matches, the decompressor window lives outside the Java heap.
     */
    @Test
    void zstdFrameThatFillsTheWholeWindowIsReadWithBoundedHeap() throws Exception {
        Assumptions.assumeTrue(Files.isExecutable(Path.of("/usr/bin/zstd")));
        Path dir = SafeFiles.newTempDir("s04-zswin");
        try {
            Path file = dir.resolve("window.hg");
            ProcessBuilder pb = new ProcessBuilder("/usr/bin/zstd", "-q", "-c", "-1", "--long=27", "--zstd=wlog=27")
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(file.toFile()));
            Files.write(file, new RawBundles.B().str("HG20").u32(14).str("Compression=ZS").done());
            Process p = pb.start();
            MessageDigest want = MessageDigest.getInstance("SHA-256");
            int block = 1 << 20;
            int blocks = 100;
            try (OutputStream o = new BufferedOutputStream(p.getOutputStream(), 1 << 16)) {
                o.write(RawBundles.partHeader("output", 0, 0));
                for (int copy = 0; copy < 2; copy++) {
                    java.util.SplittableRandom rnd = new java.util.SplittableRandom(20261203);
                    for (int i = 0; i < blocks; i++) {
                        byte[] b = new byte[block];
                        for (int k = 0; k < b.length; k += 8) {
                            long v = rnd.nextLong();
                            for (int j = 0; j < 8; j++) {
                                b[k + j] = (byte) (v >>> (8 * j));
                            }
                        }
                        want.update(b);
                        o.write(RawBundles.chunk(b));
                    }
                }
                o.write(new byte[4]); // end of payload
                o.write(new byte[4]); // end of bundle
            }
            assertThat(p.waitFor(120, TimeUnit.SECONDS)).isTrue();
            assertThat(p.exitValue()).isZero();
            assertThat(Files.size(file)).as("둘째 덩어리는 일치로 압축된다").isLessThan(130L << 20);
            MessageDigest got = MessageDigest.getInstance("SHA-256");
            long total = 0;
            try (InputStream in = Files.newInputStream(file)) {
                BundleReader r = BundleReader.open(in, ExchangeLimits.defaults());
                Part part = r.nextPart();
                byte[] buf = new byte[1 << 16];
                int k;
                while ((k = part.payload().read(buf)) >= 0) {
                    got.update(buf, 0, k);
                    total += k;
                }
                assertThat(r.nextPart()).isNull();
            }
            assertThat(total).isEqualTo(2L * blocks * block);
            assertThat(Hex.encode(got.digest())).isEqualTo(Hex.encode(want.digest()));
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void compressedBombsInsideBundlesAreStreamedWithoutHeapGrowth() throws Exception {
        long total = 1L << 30;
        for (Bundle2Writer.Compression c : new Bundle2Writer.Compression[] {Bundle2Writer.Compression.GZIP,
                Bundle2Writer.Compression.BZIP2, Bundle2Writer.Compression.ZSTD}) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            try (Bundle2Writer w = Bundle2Writer.create(bo, c)) {
                try (OutputStream p = w.beginPart("output", java.util.List.of())) {
                    byte[] zeros = new byte[1 << 20];
                    for (long i = 0; i < total; i += zeros.length) {
                        p.write(zeros);
                    }
                }
                w.finish();
            }
            assertThat(bo.size()).as("압축 결과는 입력보다 훨씬 작다 " + c).isLessThan(8 << 20);
            BundleReader r = BundleReader.open(new java.io.ByteArrayInputStream(bo.toByteArray()), ExchangeLimits.defaults());
            Part part = r.nextPart();
            long n = 0;
            byte[] buf = new byte[1 << 16];
            int k;
            while ((k = part.payload().read(buf)) >= 0) {
                n += k;
            }
            assertThat(n).as(c.toString()).isEqualTo(total);
            assertThat(r.nextPart()).isNull();
        }
    }
}
