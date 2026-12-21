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

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.exchange.Bundle2Writer.Compression;
import io.github.search5.hg4j.internal.store.RepoLayout;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.Hex;
import vectors.SafeFiles;

/**
 * 큰 파일 하나가 든 저장소에서 bundle 과 stream 을 쓴다(S04 12.3 의 big, E-66, E-68): {@code -Xmx256m} 에서 약 424 MiB(1,157,056 바이트 조각 384개)
 * 개정을 힙에 올리지 않고 보내고, 실제 hg 가 받아 같은 changeset 이 된다.
 */
@Tag("heavy")
class ExchangeWriterHeavyTest {
    private static byte[] pattern(int i) {
        return String.format("%08d line of a big revision\n", i).repeat(36158).getBytes(StandardCharsets.ISO_8859_1);
    }

    private static Path bigRepo(Path dir, int mib, int mibSecond) throws Exception {
        Path repo = dir.resolve("repo");
        TestHg.Out init = TestHg.run(dir, "init", repo.toString(), "--config", "format.use-persistent-nodemap=false");
        assertThat(init.rc()).as(init.out()).isZero();
        Path big = repo.resolve("big");
        try (OutputStream o = new BufferedOutputStream(Files.newOutputStream(big), 1 << 16)) {
            for (int i = 0; i < mib; i++) {
                o.write(pattern(i));
            }
        }
        TestHg.Out ci = TestHg.run(repo, "-R", repo.toString(), "ci", "-qAm", "big", "-d", "0 0", big.toString());
        assertThat(ci.rc()).as(ci.out()).isZero();
        if (mibSecond > 0) {
            // 둘째 개정: 가운데 한 줄만 바뀐다
            byte[] b = Files.readAllBytes(repo.resolve("small"));
            assertThat(b).isNotNull();
        }
        return repo;
    }

    private static String node0(Path repo) throws Exception {
        return TestHg.run(repo, "-R", repo.toString(), "log", "-r", "0", "-T", "{node}").out();
    }

    private static void assertHgReads(Path dir, Path repo, Path file, String node) throws Exception {
        Path dst = Files.createTempDirectory(dir, "dst-");
        assertThat(TestHg.run(dir, "init", dst.toString()).rc()).isZero();
        TestHg.Out r = TestHg.run(dst, "-R", dst.toString(), "unbundle", file.toString());
        assertThat(r.rc()).as(r.out()).isZero();
        assertThat(TestHg.run(dst, "-R", dst.toString(), "log", "-r", "0", "-T", "{node}").out()).isEqualTo(node);
        TestHg.Out v = TestHg.run(dst, "-R", dst.toString(), "verify");
        assertThat(v.rc()).as(v.out()).isZero();
    }

    @Test
    void bundleAndStreamOfA384MiBRevisionWithBoundedHeap() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("s04-bigw");
        try {
            Path repo = bigRepo(dir, 384, 0);
            String node = node0(repo);
            RepoLayout layout = RepoLayout.open(repo);
            for (String spec : new String[] {"none-v2", "gzip-v2", "none-v3"}) {
                Path out = dir.resolve("big-" + spec + ".hg");
                assertThat(BundleMaker.make(layout, spec, List.of(Hex.decode(node)), n -> 1, out)).isTrue();
                assertHgReads(dir, repo, out, node);
                Files.delete(out);
            }
            Path s = dir.resolve("big-stream.hg");
            try (OutputStream o = new BufferedOutputStream(Files.newOutputStream(s), 1 << 16)) {
                StreamClone.writeBundle(layout, Compression.NONE, o, 0);
            }
            assertHgReads(dir, repo, s, node);
            // wire stream_out 도 같은 힙에서 흘려 쓴다
            long[] count = {0};
            StreamClone.streamOut(layout, new OutputStream() {
                @Override
                public void write(int b) {
                    count[0]++;
                }

                @Override
                public void write(byte[] b, int off, int len) {
                    count[0] += len;
                }
            }, 0);
            assertThat(count[0]).isPositive();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void bzip2AndZstdBundlesOfAMediumRevisionAreReadByRealHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("s04-medw");
        try {
            Path repo = bigRepo(dir, 6, 0);
            String node = node0(repo);
            RepoLayout layout = RepoLayout.open(repo);
            for (String spec : new String[] {"bzip2-v2", "zstd-v2", "bzip2-v1", "gzip-v1"}) {
                Path out = dir.resolve("med-" + spec + ".hg");
                assertThat(BundleMaker.make(layout, spec, List.of(Hex.decode(node)), n -> 1, out)).isTrue();
                assertHgReads(dir, repo, out, node);
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void failingOutputLeavesNoEndMarkersAndFileIsNotCreated() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("s04-failw");
        try {
            Path repo = bigRepo(dir, 3, 0);
            String node = node0(repo);
            RepoLayout layout = RepoLayout.open(repo);
            java.io.ByteArrayOutputStream got = new java.io.ByteArrayOutputStream();
            OutputStream failing = new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    write(new byte[] {(byte) b}, 0, 1);
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    if (got.size() + len > 1_000_000) {
                        throw new IOException("disk full");
                    }
                    got.write(b, off, len);
                }
            };
            BundleSpec spec = BundleSpec.parse("none-v2", true);
            org.assertj.core.api.Assertions.assertThatThrownBy(
                    () -> BundleMaker.write(layout, spec, List.of(Hex.decode(node)), n -> 1, failing))
                    .isInstanceOf(IOException.class);
            // 이미 나간 바이트는 끝 표시가 없어 받는 쪽이 잘림으로 거절한다
            BundleReader r = BundleReader.open(new java.io.ByteArrayInputStream(got.toByteArray()), ExchangeLimits.defaults());
            Part p = r.nextPart();
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> {
                p.payload().readAllBytes();
                r.nextPart();
            }).isInstanceOf(BundleException.class);
            // 파일로 만들다 실패하면 임시 파일이 남지 않는다
            Path target = dir.resolve("never.hg");
            Files.setPosixFilePermissions(dir, java.util.EnumSet.of(java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                    java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE));
            org.assertj.core.api.Assertions.assertThatThrownBy(
                    () -> BundleMaker.make(layout, "none-v2", List.of(Hex.decode(node)), n -> 1, target))
                    .isInstanceOf(IOException.class);
            Files.setPosixFilePermissions(dir, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
            assertThat(Files.exists(target)).isFalse();
        } finally {
            Files.setPosixFilePermissions(dir, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
            SafeFiles.deleteTree(dir);
        }
    }
}
