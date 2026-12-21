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
package io.github.search5.hg4j.internal.push;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.exchange.Bundle2Writer;
import io.github.search5.hg4j.internal.exchange.BundleReader;
import io.github.search5.hg4j.internal.exchange.ExchangeLimits;
import io.github.search5.hg4j.internal.exchange.Part;
import io.github.search5.hg4j.internal.exchange.PartParam;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.transport.BundleSpec;
import java.io.BufferedOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Large pushes (S07 section 13), run under {@code -Xmx256m}. One test pushes two revisions that contain a single 384 MiB file;
 * the request body is spooled to a temporary file instead of being held in the heap, no spool file remains afterwards, and a real
 * {@code hg} can {@code verify} and {@code log} the result. The other pushes 50,000 revisions with a bounded heap. Requires a
 * real {@code hg}; tagged {@code heavy}.
 */
@Tag("heavy")
class S07HeavyTest {
    private static final int MIB = 384;

    private static byte[] pattern(int i) {
        java.util.SplittableRandom rnd = new java.util.SplittableRandom(i);
        byte[] b = new byte[1 << 20];
        for (int k = 0; k < b.length; k++) {
            b[k] = (k % 64 == 63) ? (byte) '\n' : (byte) ('a' + rnd.nextInt(26));
        }
        return b;
    }

    private static void writeBig(Path file, int changeAt) throws Exception {
        try (OutputStream o = new BufferedOutputStream(Files.newOutputStream(file), 1 << 16)) {
            for (int i = 0; i < MIB; i++) {
                o.write(pattern(i == changeAt ? i + 100000 : i));
            }
        }
    }

    @Test
    void pushOfLargeRevisionsWithBoundedHeap() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("s07heavy-");
        try {
            Path src = dir.resolve("src");
            assertThat(TestHg.run(dir, "init", src.toString(), "--config", "format.use-persistent-nodemap=false").rc()).isZero();
            Path big = src.resolve("big");
            writeBig(big, -1);
            assertThat(TestHg.run(src, "-R", src.toString(), "ci", "-qAm", "one", "-d", "0 0", big.toString()).rc()).isZero();
            writeBig(big, MIB / 2);
            assertThat(TestHg.run(src, "-R", src.toString(), "ci", "-qm", "two", "-d", "1 0", big.toString()).rc()).isZero();
            Files.delete(big);
            Path bundle = dir.resolve("big.hg");
            try (Hg h = Hg.open(src, OpenOptions.defaults().environment(HgEnvironment.builder()
                    .addressPolicy(AddressPolicy.builder().allowLocalSources(true).build()).build()))) {
                h.bundle().setOutput(bundle).setSpec(BundleSpec.parse("none-v2")).setAll(true).call();
            }
            // Push request body: a replycaps part followed by the bundle's changegroup part, streamed through without buffering
            Path body = dir.resolve("push-body");
            try (InputStream in = new java.io.BufferedInputStream(Files.newInputStream(bundle), 1 << 16);
                    BundleReader r = BundleReader.open(in, ExchangeLimits.defaults());
                    OutputStream out = new BufferedOutputStream(Files.newOutputStream(body), 1 << 16);
                    Bundle2Writer w = Bundle2Writer.create(out, Bundle2Writer.Compression.NONE)) {
                w.writePart("REPLYCAPS", List.of(), "HG20\nchangegroup=01,02,03".getBytes(StandardCharsets.ISO_8859_1));
                Part p;
                while ((p = r.nextPart()) != null) {
                    if (p.kind().equals("changegroup")) {
                        try (OutputStream po = w.beginPart("CHANGEGROUP", List.of(PartParam.mandatory("version",
                                new String(p.param("version"), StandardCharsets.ISO_8859_1))))) {
                            p.payload().transferTo(po);
                        }
                    }
                }
                w.finish();
            }
            Files.delete(bundle);
            Path dest = dir.resolve("dest");
            assertThat(TestHg.run(dir, "init", dest.toString(), "--config", "format.use-persistent-nodemap=false").rc()).isZero();
            OpenRepo open = OpenRepo.open(dest, HgEnvironment.builder().build());
            PushResponse resp;
            // S07 R-102: the peak size of the repository directory while receiving must not exceed the final size, plus the received
            // body, plus the two largest texts (a revision too big for the heap keeps its base text and its new text in files), plus
            // 4 MiB of slack. A measured run peaked at 1,452,743,409 bytes = 243,267,834 final + 403,752,107 body + 805,306,368 for
            // the two texts (each about 384 MiB).
            java.util.concurrent.atomic.AtomicLong peak = new java.util.concurrent.atomic.AtomicLong();
            java.util.concurrent.atomic.AtomicBoolean sampling = new java.util.concurrent.atomic.AtomicBoolean(true);
            java.util.concurrent.atomic.AtomicReference<String> peakFiles = new java.util.concurrent.atomic.AtomicReference<>("");
            Thread sampler = new Thread(() -> {
                while (sampling.get()) {
                    long now = treeBytes(dest);
                    if (now > peak.get()) {
                        peak.set(now);
                        peakFiles.set(bigFiles(dest));
                    }
                    try {
                        Thread.sleep(2);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            });
            sampler.start();
            try (InputStream in = new java.io.BufferedInputStream(Files.newInputStream(body), 1 << 16)) {
                resp = new PushReceiver(open, new PushPolicy()).unbundle(new UnbundleRequest(in));
            } finally {
                sampling.set(false);
                sampler.join();
            }
            assertThat(resp.rejected()).isFalse();
            assertThat(resp.newNodes()).hasSize(2);
            assertThat(peak.get()).as("받는 동안 최대 크기, 그때의 큰 파일: " + peakFiles.get()).isLessThanOrEqualTo(treeBytes(dest) + Files.size(body) + 2L * MIB * (1L << 20) + (4L << 20));
            TestHg.Out v = TestHg.run(dir, "-R", dest.toString(), "verify", "-q");
            assertThat(v.rc()).as(v.out()).isZero();
            TestHg.Out l = TestHg.run(dir, "-R", dest.toString(), "log", "-T", "{rev}:{phase} ");
            assertThat(l.out().trim()).isEqualTo("1:public 0:public");
            try (Stream<Path> s = Files.walk(dest.resolve(".hg"))) {
                assertThat(s.filter(p -> {
                    String n = p.getFileName().toString();
                    return n.startsWith("push-recv-") || n.startsWith("recv-") || n.endsWith(".tmp");
                }).count()).isZero();
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    private static String bigFiles(Path root) {
        try (Stream<Path> s = Files.walk(root)) {
            return s.filter(Files::isRegularFile).map(f -> {
                try {
                    return root.relativize(f) + "=" + Files.size(f);
                } catch (java.io.IOException e) {
                    return "";
                }
            }).filter(x -> x.length() > 0).collect(java.util.stream.Collectors.joining(", "));
        } catch (java.io.IOException | java.io.UncheckedIOException e) {
            return "";
        }
    }

    private static long treeBytes(Path root) {
        try (Stream<Path> s = Files.walk(root)) {
            return s.filter(Files::isRegularFile).mapToLong(f -> {
                try {
                    return Files.size(f);
                } catch (java.io.IOException e) {
                    return 0L; // a temporary file that was deleted after it was listed
                }
            }).sum();
        } catch (java.io.IOException | java.io.UncheckedIOException e) {
            return 0L;
        }
    }

    private static byte[] fullTextDelta(byte[] text) {
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(12 + text.length);
        b.putInt(0).putInt(0).putInt(text.length).put(text);
        return b.array();
    }

    /** Pushing 50,000 revisions (one changeset, one manifest and one file revision each) succeeds under -Xmx256m (S07 section 13). */
    @Test
    void pushOfFiftyThousandRevisionsWithBoundedHeap() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        final int n = 50_000;
        Path dir = SafeFiles.newTempDir("s07many-");
        try {
            byte[] zero = new byte[20];
            byte[][] fnode = new byte[n][];
            byte[][] mnode = new byte[n][];
            byte[][] cnode = new byte[n][];
            for (int i = 0; i < n; i++) {
                fnode[i] = io.github.search5.hg4j.internal.revlog.NodeHash.of(i == 0 ? zero : fnode[i - 1], zero, fileText(i));
                mnode[i] = io.github.search5.hg4j.internal.revlog.NodeHash.of(i == 0 ? zero : mnode[i - 1], zero, manifestText(fnode[i]));
                cnode[i] = io.github.search5.hg4j.internal.revlog.NodeHash.of(i == 0 ? zero : cnode[i - 1], zero,
                        changesetText(mnode[i], i));
            }
            Path body = dir.resolve("push-body");
            try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(body), 1 << 16);
                    Bundle2Writer w = Bundle2Writer.create(out, Bundle2Writer.Compression.NONE)) {
                w.writePart("REPLYCAPS", List.of(), "HG20\nchangegroup=01,02,03".getBytes(StandardCharsets.ISO_8859_1));
                try (OutputStream po = w.beginPart("CHANGEGROUP", List.of(PartParam.mandatory("version", "03")))) {
                    io.github.search5.hg4j.internal.exchange.ChangegroupWriter cg =
                            new io.github.search5.hg4j.internal.exchange.ChangegroupWriter(po, 3);
                    cg.startSegment(new io.github.search5.hg4j.internal.exchange.Segment(
                            io.github.search5.hg4j.internal.exchange.Segment.Kind.CHANGELOG, new byte[0]));
                    for (int i = 0; i < n; i++) {
                        cg.addDelta(cnode[i], i == 0 ? zero : cnode[i - 1], zero, zero, cnode[i], 0, fullTextDelta(changesetText(mnode[i], i)));
                    }
                    cg.startSegment(new io.github.search5.hg4j.internal.exchange.Segment(
                            io.github.search5.hg4j.internal.exchange.Segment.Kind.MANIFEST, new byte[0]));
                    for (int i = 0; i < n; i++) {
                        cg.addDelta(mnode[i], i == 0 ? zero : mnode[i - 1], zero, zero, cnode[i], 0, fullTextDelta(manifestText(fnode[i])));
                    }
                    cg.startSegment(new io.github.search5.hg4j.internal.exchange.Segment(
                            io.github.search5.hg4j.internal.exchange.Segment.Kind.FILE, "f".getBytes(StandardCharsets.US_ASCII)));
                    for (int i = 0; i < n; i++) {
                        cg.addDelta(fnode[i], i == 0 ? zero : fnode[i - 1], zero, zero, cnode[i], 0, fullTextDelta(fileText(i)));
                    }
                    cg.finish();
                }
                w.finish();
            }
            Path dest = dir.resolve("dest");
            assertThat(TestHg.run(dir, "init", dest.toString(), "--config", "format.use-persistent-nodemap=false").rc()).isZero();
            OpenRepo open = OpenRepo.open(dest, HgEnvironment.builder().build());
            PushResponse resp;
            try (InputStream in = new java.io.BufferedInputStream(Files.newInputStream(body), 1 << 16)) {
                resp = new PushReceiver(open, new PushPolicy()).unbundle(new UnbundleRequest(in));
            }
            assertThat(resp.rejected()).as(new String(resp.bodyBytes(), StandardCharsets.ISO_8859_1)).isFalse();
            assertThat(resp.newNodes()).hasSize(n);
            TestHg.Out v = TestHg.run(dir, "-R", dest.toString(), "verify", "-q");
            assertThat(v.rc()).as(v.out()).isZero();
            TestHg.Out l = TestHg.run(dir, "-R", dest.toString(), "log", "-r", "tip", "-T", "{rev}:{phase}");
            assertThat(l.out().trim()).isEqualTo((n - 1) + ":public");
            try (Stream<Path> s = Files.walk(dest.resolve(".hg"))) {
                assertThat(s.filter(p -> {
                    String nm = p.getFileName().toString();
                    return nm.startsWith("push-recv-") || nm.startsWith("recv-") || nm.endsWith(".tmp");
                }).count()).isZero();
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    private static byte[] fileText(int i) {
        return ("content " + i + "\n").getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] manifestText(byte[] fnode) {
        return ("f\0" + java.util.HexFormat.of().formatHex(fnode) + "\n").getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] changesetText(byte[] mnode, int i) {
        return (java.util.HexFormat.of().formatHex(mnode) + "\nuser\n" + i + " 0\nf\n\nrevision " + i)
                .getBytes(StandardCharsets.US_ASCII);
    }
}
