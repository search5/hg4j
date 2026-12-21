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
import io.github.search5.hg4j.transport.Credentials;
import io.github.search5.hg4j.transport.SshHostVerification;
import java.io.BufferedOutputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * 큰 파일이 든 원본의 HTTP, SSH pull(S08 13절): {@code -Xmx256m} 에서 384 MiB 파일 두 개정(둘째는 가운데 1 MiB 조각만 바뀜)을 응답을 힙에
 * 모으지 않고 임시 파일에 받아 적용한다. 끝난 뒤 임시 파일이 남지 않고 실제 hg 가 verify 로 읽는다.
 */
@Tag("heavy")
class S08RemoteHeavyTest {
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

    private static Path bigRepo(Path dir) throws Exception {
        Path repo = dir.resolve("src");
        assertThat(TestHg.run(dir, "init", repo.toString(), "--config", "format.use-persistent-nodemap=false").rc()).isZero();
        Path big = repo.resolve("big");
        writeBig(big, -1);
        assertThat(TestHg.run(repo, "-R", repo.toString(), "ci", "-qAm", "one", "-d", "0 0", big.toString()).rc()).isZero();
        writeBig(big, MIB / 2);
        assertThat(TestHg.run(repo, "-R", repo.toString(), "ci", "-qm", "two", "-d", "1 0", big.toString()).rc()).isZero();
        Files.delete(big);
        return repo;
    }

    private static long leftovers(Path repo) throws Exception {
        try (Stream<Path> s = Files.walk(repo.resolve(".hg"))) {
            return s.filter(p -> {
                String n = p.getFileName().toString();
                return n.startsWith("recv-") || n.startsWith("pull-") || n.startsWith("unbundle-") || n.endsWith(".tmp")
                        || n.equals("journal");
            }).count();
        }
    }

    private static void check(Path dir, Path repo) throws Exception {
        TestHg.Out v = TestHg.run(dir, "-R", repo.toString(), "verify", "-q");
        assertThat(v.rc()).as(v.out()).isZero();
        assertThat(TestHg.run(dir, "-R", repo.toString(), "log", "-T", "{rev} ").out().trim()).isEqualTo("1 0");
        assertThat(leftovers(repo)).isZero();
    }

    @Test
    void largeRevisionsOverHttpAndSshWithBoundedHeap() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("s08rheavy-");
        try {
            bigRepo(dir);
            HgEnvironment env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
            Path viaHttp = dir.resolve("viaHttp");
            assertThat(TestHg.run(dir, "init", viaHttp.toString(), "--config", "format.use-persistent-nodemap=false").rc()).isZero();
            try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(dir, dir.resolve("src"), java.util.List.of());
                    Hg h = Hg.open(viaHttp, OpenOptions.defaults().environment(env))) {
                assertThat(h.pull().setSource("http://127.0.0.1:" + serve.port + "/").call().newNodes()).hasSize(2);
            }
            check(dir, viaHttp);
            Path viaSsh = dir.resolve("viaSsh");
            assertThat(TestHg.run(dir, "init", viaSsh.toString(), "--config", "format.use-persistent-nodemap=false").rc()).isZero();
            try (RemoteFixtures.SshHg ssh = new RemoteFixtures.SshHg(dir);
                    Hg h = Hg.open(viaSsh, OpenOptions.defaults().environment(env))) {
                var r = h.pull().setSource("ssh://u@127.0.0.1:" + ssh.port + "/src")
                        .setCredentials(Credentials.sshKey("u", ssh.clientKeyFile, null,
                                new SshHostVerification.PinnedFingerprints(Set.of(ssh.hostFingerprint))))
                        .call();
                assertThat(r.newNodes()).hasSize(2);
            }
            check(dir, viaSsh);
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    /** stream 받기(R-88): 384 MiB 파일 저장소를 -Xmx256m 에서 임시 폴더로 흘려 받고 한 트랜잭션으로 놓는다. */
    @Test
    void largeStreamIsReceivedWithBoundedHeap() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("s08rstream-");
        try {
            Path src = bigRepo(dir);
            HgEnvironment env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
            Path dst = dir.resolve("viaStream");
            assertThat(TestHg.run(dir, "init", dst.toString(), "--config", "format.use-persistent-nodemap=false").rc()).isZero();
            try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(dir, src, java.util.List.of());
                    Hg h = Hg.open(dst, OpenOptions.defaults().environment(env))) {
                assertThat(h.pull().setSource("http://127.0.0.1:" + serve.port + "/").setStream(true).call().newNodes()).hasSize(2);
            }
            check(dir, dst);
            assertThat(Files.size(dst.resolve(".hg/store/data/big.d")) + Files.size(dst.resolve(".hg/store/data/big.i")))
                    .isEqualTo(Files.size(src.resolve(".hg/store/data/big.d")) + Files.size(src.resolve(".hg/store/data/big.i")));
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    // ---- 개정 5만 개(S08 13절): 공통 찾기와 받기가 개정 수에 비례하는 상태를 개정마다 수십 바이트로만 쓴다

    private static byte[] fullTextDelta(byte[] text) {
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(12 + text.length);
        b.putInt(0).putInt(0).putInt(text.length).put(text);
        return b.array();
    }

    private static byte[] fileText(int i) {
        return ("content " + i + "\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    }

    private static byte[] manifestText(byte[] fnode) {
        return ("f\0" + java.util.HexFormat.of().formatHex(fnode) + "\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    }

    private static byte[] changesetText(byte[] mnode, int i) {
        return (java.util.HexFormat.of().formatHex(mnode) + "\nuser\n" + i + " 0\nf\n\nrevision " + i)
                .getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    }

    /** 개정 {@code n} 개의 일직선 저장소 {@code dir/src} 를 만든다(파일 {@code f} 하나의 글 한 줄이 개정마다 바뀐다; 받는 쪽 상태가 개정 수에 비례하는지 본다). */
    private static Path buildManyRepo(Path dir, int n) throws Exception {
        byte[] zero = new byte[20];
        byte[][] fnode = new byte[n][];
        byte[][] mnode = new byte[n][];
        byte[][] cnode = new byte[n][];
        for (int i = 0; i < n; i++) {
            fnode[i] = io.github.search5.hg4j.internal.revlog.NodeHash.of(i == 0 ? zero : fnode[i - 1], zero, fileText(i));
            mnode[i] = io.github.search5.hg4j.internal.revlog.NodeHash.of(i == 0 ? zero : mnode[i - 1], zero, manifestText(fnode[i]));
            cnode[i] = io.github.search5.hg4j.internal.revlog.NodeHash.of(i == 0 ? zero : cnode[i - 1], zero, changesetText(mnode[i], i));
        }
        Path bundle = dir.resolve("many.hg");
        try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(bundle), 1 << 16);
                var w = io.github.search5.hg4j.internal.exchange.Bundle2Writer.create(out,
                        io.github.search5.hg4j.internal.exchange.Bundle2Writer.Compression.NONE)) {
            try (OutputStream po = w.beginPart("CHANGEGROUP",
                    java.util.List.of(io.github.search5.hg4j.internal.exchange.PartParam.mandatory("version", "03")))) {
                var cg = new io.github.search5.hg4j.internal.exchange.ChangegroupWriter(po, 3);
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
                        io.github.search5.hg4j.internal.exchange.Segment.Kind.FILE,
                        "f".getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
                for (int i = 0; i < n; i++) {
                    cg.addDelta(fnode[i], i == 0 ? zero : fnode[i - 1], zero, zero, cnode[i], 0, fullTextDelta(fileText(i)));
                }
                cg.finish();
            }
            w.finish();
        }
        Path src = dir.resolve("src");
        assertThat(TestHg.run(dir, "init", src.toString(), "--config", "format.use-persistent-nodemap=false").rc()).isZero();
        HgEnvironment env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
        try (Hg h = Hg.open(src, OpenOptions.defaults().environment(env))) {
            assertThat(h.unbundle().setSource(bundle).call().newNodes()).hasSize(n);
        }
        Files.delete(bundle);
        return src;
    }

    @Test
    void fiftyThousandRevisionsOverHttpWithBoundedHeap() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        final int n = 50_000;
        Path dir = SafeFiles.newTempDir("s08rmany-");
        try {
            Path src = buildManyRepo(dir, n);
            HgEnvironment env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
            Path dst = dir.resolve("dst");
            assertThat(TestHg.run(dir, "init", dst.toString(), "--config", "format.use-persistent-nodemap=false").rc()).isZero();
            try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(dir, src, java.util.List.of());
                    Hg h = Hg.open(dst, OpenOptions.defaults().environment(env))) {
                assertThat(h.pull().setSource("http://127.0.0.1:" + serve.port + "/").call().newNodes()).hasSize(n);
                // 두 번째 pull 은 공통 찾기만(새 것 없음)
                assertThat(h.pull().setSource("http://127.0.0.1:" + serve.port + "/").call().newNodes()).isEmpty();
            }
            TestHg.Out v = TestHg.run(dir, "-R", dst.toString(), "verify", "-q");
            assertThat(v.rc()).as(v.out()).isZero();
            assertThat(TestHg.run(dir, "-R", dst.toString(), "log", "-r", "tip", "-T", "{rev}:{phase}").out().trim())
                    .isEqualTo((n - 1) + ":public");
            assertThat(leftovers(dst)).isZero();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    /** 같은 개정 5만 개를 SSH 로 받는다(서버는 실제 hg 의 {@code serve --stdio}; HTTP 와 같은 상태 크기 조건). */
    @Test
    void fiftyThousandRevisionsOverSshWithBoundedHeap() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        final int n = 50_000;
        Path dir = SafeFiles.newTempDir("s08rmanyssh-");
        try {
            buildManyRepo(dir, n);
            HgEnvironment env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
            Path dst = dir.resolve("dst");
            assertThat(TestHg.run(dir, "init", dst.toString(), "--config", "format.use-persistent-nodemap=false").rc()).isZero();
            try (RemoteFixtures.SshHg ssh = new RemoteFixtures.SshHg(dir);
                    Hg h = Hg.open(dst, OpenOptions.defaults().environment(env))) {
                var cred = Credentials.sshKey("u", ssh.clientKeyFile, null,
                        new SshHostVerification.PinnedFingerprints(Set.of(ssh.hostFingerprint)));
                assertThat(h.pull().setSource("ssh://u@127.0.0.1:" + ssh.port + "/src").setCredentials(cred).call().newNodes())
                        .hasSize(n);
                assertThat(h.pull().setSource("ssh://u@127.0.0.1:" + ssh.port + "/src").setCredentials(cred).call().newNodes())
                        .isEmpty();
            }
            TestHg.Out v = TestHg.run(dir, "-R", dst.toString(), "verify", "-q");
            assertThat(v.rc()).as(v.out()).isZero();
            assertThat(TestHg.run(dir, "-R", dst.toString(), "log", "-r", "tip", "-T", "{rev}:{phase}").out().trim())
                    .isEqualTo((n - 1) + ":public");
            assertThat(leftovers(dst)).isZero();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
