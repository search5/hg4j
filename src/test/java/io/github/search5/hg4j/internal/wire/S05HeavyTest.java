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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.query.OpenRepo;
import java.io.BufferedOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Large input (S05 18.1, section 19): under {@code -Xmx256m}, on a repository holding a file of about 424 MiB (384 chunks),
 * {@code getbundle} (bundle2, legacy path, stream), {@code changegroup}, {@code stream_out}, {@code get_cached_bundle_inline},
 * {@code getlfile} and {@code putlfile} complete by streaming, without collecting the data in the heap.
 */
@Tag("heavy")
class S05HeavyTest {
    /** Number of chunks. One chunk is about 1.1 MiB (the length of {@code pattern}), so the file is about 424 MiB. */
    private static final int CHUNKS = 384;

    private static long drain(WireResponse r) throws Exception {
        long[] n = {0};
        try (WireResponse resp = r) {
            resp.writeTo(new OutputStream() {
                @Override
                public void write(int b) {
                    n[0]++;
                }

                @Override
                public void write(byte[] b, int off, int len) {
                    n[0] += len;
                }
            });
        }
        return n[0];
    }

    private static byte[] pattern(int i) {
        return String.format("%08d line of a big revision\n", i).repeat(36158).getBytes(StandardCharsets.ISO_8859_1);
    }

    private static void writeBig(Path file, int chunks) throws Exception {
        try (OutputStream o = new BufferedOutputStream(Files.newOutputStream(file), 1 << 16)) {
            for (int i = 0; i < chunks; i++) {
                o.write(pattern(i));
            }
        }
    }

    @Test
    void aLargeFileFlowsThroughEveryStreamingCommandWithBoundedHeap() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("s05-heavy");
        try {
            Path repo = dir.resolve("repo");
            assertThat(TestHg.run(dir, "init", repo.toString(), "--config", "format.use-persistent-nodemap=false").rc()).isZero();
            Path big = repo.resolve("big");
            writeBig(big, CHUNKS);
            TestHg.Out ci = TestHg.run(repo, "-R", repo.toString(), "ci", "-qAm", "big", "-d", "0 0", big.toString());
            assertThat(ci.rc()).as(ci.out()).isZero();
            Files.writeString(repo.resolve(".hg/hgrc"), "[web]\nallow-push = *\n[extensions]\nclonebundles =\n");
            OpenRepo open = OpenRepo.open(repo, HgEnvironment.builder().build());
            WireServer server = new WireServer(open, new WireOptions());
            String caps = "HG20,bundle2=HG20%0Achangegroup%3D01%2C02%2C03%0Alistkeys%0Aphases%3Dheads%0Astream%3Dv2";
            // The changegroup inside bundle2
            long cg = drain(server.execute(WireRequest.of("getbundle", WireRequest.Transport.HTTP).arg("bundlecaps", caps)));
            assertThat(cg).isGreaterThan(CHUNKS * 1024L * 1024L / 2);
            // The legacy path (changegroup 01 without a header) and the changegroup command
            long old = drain(server.execute(WireRequest.of("getbundle", WireRequest.Transport.HTTP)));
            assertThat(old).isGreaterThan(CHUNKS * 1024L * 1024L / 2);
            WireResponse cgCmd = server.execute(WireRequest.of("changegroup", WireRequest.Transport.HTTP).arg("roots", "0".repeat(40)));
            assertThat(cgCmd.kind()).isEqualTo(WireResponse.Kind.STREAM);
            assertThat(drain(cgCmd)).isEqualTo(old);
            // stream (STREAM2 of bundle2, and stream_out)
            long st = drain(server.execute(WireRequest.of("getbundle", WireRequest.Transport.HTTP).arg("bundlecaps", caps)
                    .arg("stream", "1").arg("cg", "0")));
            assertThat(st).isGreaterThan(1000L); // the store is compressed, so the file size is small
            WireResponse so = server.execute(WireRequest.of("stream_out", WireRequest.Transport.HTTP));
            assertThat(so.kind()).isEqualTo(WireResponse.Kind.RAWSTREAM);
            assertThat(drain(so)).isGreaterThan(1000L);
            // An inline clone bundle placed by the application: the file is streamed as is
            Files.createDirectories(repo.resolve(".hg/bundle-cache"));
            Path cached = repo.resolve(".hg/bundle-cache/big.hg");
            writeBig(cached, 300);
            long inline = drain(server.execute(WireRequest.of("get_cached_bundle_inline", WireRequest.Transport.HTTP).arg("path", "big.hg")));
            int varintLen = (64 - Long.numberOfLeadingZeros(Files.size(cached)) + 6) / 7; // 7 bits per byte
            assertThat(inline).isEqualTo(Files.size(cached) + varintLen);
            // largefiles: received with putlfile and served with getlfile
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            try (InputStream in = Files.newInputStream(big)) {
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) {
                    md.update(buf, 0, n);
                }
            }
            String sha = HexFormat.of().formatHex(md.digest());
            Files.writeString(repo.resolve(".hg/requires"), Files.readString(repo.resolve(".hg/requires")) + "largefiles\n");
            OpenRepo lf = OpenRepo.open(repo, HgEnvironment.builder().build());
            WireServer lfServer = new WireServer(lf, new WireOptions());
            try (InputStream body = Files.newInputStream(big)) {
                WireResponse put = lfServer.execute(WireRequest.of("putlfile", WireRequest.Transport.HTTP).arg("sha", sha).body(body));
                assertThat(put.kind()).isEqualTo(WireResponse.Kind.PUSH);
                assertThat(new String(put.toBytes(), StandardCharsets.ISO_8859_1)).isEqualTo("0\n");
            }
            WireResponse stat = lfServer.execute(WireRequest.of("statlfile", WireRequest.Transport.HTTP).arg("sha", sha));
            assertThat(new String(stat.toBytes(), StandardCharsets.ISO_8859_1)).isEqualTo("0\n");
            assertThat(drain(lfServer.execute(WireRequest.of("getlfile", WireRequest.Transport.HTTP).arg("sha", sha))))
                    .isEqualTo(Files.size(big) + (Files.size(big) + "\n").length());
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
