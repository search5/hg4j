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
 * HTTP and SSH pull from a source holding a large file (S08 section 13): under {@code -Xmx256m}, two revisions of a 384 MiB file (the second changes only a 1 MiB piece in the middle) are received into a
 * temporary file without collecting the response on the heap, and applied. Afterwards no temporary file remains and real hg reads the result with verify.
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

    /** Stream receive (R-88): receives a 384 MiB file repository under -Xmx256m into a temporary folder and applies it in one transaction. */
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

    // ---- 50,000 revisions (S08 section 13): state that grows with the revision count during common-ancestor discovery and receiving uses only tens of bytes per revision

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

    /** Builds a linear repository {@code dir/src} of {@code n} revisions (one text line of the single file {@code f} changes per revision; checks whether the receiving side's state grows with the revision count). */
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
                // the second pull only does discovery (nothing new)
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

    /** Receives the same 50,000 revisions over SSH (the server is real hg {@code serve --stdio}; same state-size condition as HTTP). */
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
