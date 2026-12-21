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
package io.github.search5.hg4j.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.transport.BundleSpec;
import java.io.BufferedOutputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * 큰 파일이 든 원본의 bundle, unbundle, pull, fork(S08 13절): {@code -Xmx256m} 에서 160 MiB 파일 두 개정(둘째는 가운데 1 MiB 조각만 바뀜)을
 * 힙에 올리지 않고 만들고 적용하며, 끝난 뒤 임시 파일이 남지 않고 실제 hg 가 verify 로 읽는다.
 */
@Tag("heavy")
class S08HeavyTest {
    private static final int MIB = 160;

    /** 압축이 거의 안 되는 1 MiB 줄 글(번호가 같으면 같은 내용). */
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
                byte[] p = pattern(i);
                if (i == changeAt) {
                    p = pattern(i + 100000);
                }
                o.write(p);
            }
        }
    }

    private static Path bigRepo(Path dir) throws Exception {
        Path repo = dir.resolve("src");
        assertThat(TestHg.run(dir, "init", repo.toString(), "--config", "format.use-persistent-nodemap=false").rc()).isZero();
        Path big = repo.resolve("big");
        writeBig(big, -1);
        TestHg.Out c1 = TestHg.run(repo, "-R", repo.toString(), "ci", "-qAm", "one", "-d", "0 0", big.toString());
        assertThat(c1.rc()).as(c1.out()).isZero();
        writeBig(big, MIB / 2);
        TestHg.Out c2 = TestHg.run(repo, "-R", repo.toString(), "ci", "-qm", "two", "-d", "1 0", big.toString());
        assertThat(c2.rc()).as(c2.out()).isZero();
        Files.delete(big);
        return repo;
    }

    private static Hg open(Path repo) throws Exception {
        return Hg.open(repo, OpenOptions.defaults().environment(HgEnvironment.builder()
                .addressPolicy(AddressPolicy.builder().allowLocalSources(true).build()).build()));
    }

    private static void assertReadable(Path dir, Path repo) throws Exception {
        TestHg.Out v = TestHg.run(dir, "-R", repo.toString(), "verify", "-q");
        assertThat(v.rc()).as(v.out()).isZero();
        TestHg.Out l = TestHg.run(dir, "-R", repo.toString(), "log", "-T", "{rev} ");
        assertThat(l.out().trim()).isEqualTo("1 0");
    }

    private static long leftovers(Path repo) throws Exception {
        try (Stream<Path> s = Files.walk(repo.resolve(".hg"))) {
            return s.filter(p -> {
                String n = p.getFileName().toString();
                return n.startsWith("recv-") || n.startsWith("pull-") || n.startsWith("unbundle-") || n.endsWith(".tmp");
            }).count();
        }
    }

    @Test
    void bundleUnbundlePullAndForkOfLargeRevisionsWithBoundedHeap() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("s08heavy-");
        try {
            Path src = bigRepo(dir);
            Path bundle = dir.resolve("big.hg");
            try (Hg h = open(src)) {
                var r = h.bundle().setOutput(bundle).setSpec(BundleSpec.parse("none-v2")).setAll(true).call();
                assertThat(r.changesetCount()).isEqualTo(2);
            }
            // unbundle
            Path viaUnbundle = dir.resolve("viaUnbundle");
            assertThat(TestHg.run(dir, "init", viaUnbundle.toString(), "--config", "format.use-persistent-nodemap=false").rc())
                    .isZero();
            try (Hg h = open(viaUnbundle)) {
                assertThat(h.unbundle().setSource(bundle).call().newNodes()).hasSize(2);
            }
            assertReadable(dir, viaUnbundle);
            assertThat(leftovers(viaUnbundle)).isZero();
            Files.delete(bundle);
            // pull(로컬 원본)
            Path viaPull = dir.resolve("viaPull");
            assertThat(TestHg.run(dir, "init", viaPull.toString(), "--config", "format.use-persistent-nodemap=false").rc())
                    .isZero();
            try (Hg h = open(viaPull)) {
                assertThat(h.pull().setSource(src.toString()).call().newNodes()).hasSize(2);
            }
            assertReadable(dir, viaPull);
            assertThat(leftovers(viaPull)).isZero();
            // fork(하드 링크): 디스크가 거의 늘지 않는다
            Path fork = dir.resolve("fork");
            try (Hg h = open(src)) {
                assertThat(h.fork().setDestination(fork).call().hardLinked()).isTrue();
            }
            assertReadable(dir, fork);
            long linked = 0;
            long total = 0;
            try (Stream<Path> s = Files.walk(fork.resolve(".hg/store/data"))) {
                for (Path p : (Iterable<Path>) s::iterator) {
                    if (Files.isRegularFile(p)) {
                        total += Files.size(p);
                        if ((Integer) Files.getAttribute(p, "unix:nlink") > 1) {
                            linked += Files.size(p);
                        }
                    }
                }
            }
            assertThat(total).isGreaterThan(MIB * 1000L * 1000L / 4);
            assertThat(linked).isEqualTo(total);
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
