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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.SignatureEntry;
import io.github.search5.hg4j.write.BookmarkExpectation;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.FileMode;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.bouncycastle.bcpg.ArmoredOutputStream;
import org.junit.jupiter.api.Test;

/**
 * Gaps in S12 signing (R3b2-27, 30, 31) and concurrency: the shape of the bytes the signer returns, the end, flags and directory form of the parent {@code .hgsigs}, a
 * symlink for the local signature file, several signing commits on the same parent, and concurrent local signing.
 */
class S12SignShapesTest {
    private static final HgUser USER = new HgUser("s <s@example.test>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static Hg open(Path r) throws Exception {
        return Hg.open(r, OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build()));
    }

    private static byte[] cat(SigLab lab, Path r, String rev, String file) throws Exception {
        return lab.runFull(r, lab.env(null), null, "/usr/bin/hg", "cat", "-r", rev, file).out();
    }

    private static NodeId tip(SigLab lab, Path r) throws Exception {
        return NodeId.fromHex(lab.hgOut(r, null, "log", "-r", "tip", "-T", "{node}").strip());
    }

    private static NodeId commitSigs(Hg hg, NodeId parent, byte[] content, FileMode mode) throws Exception {
        return hg.commit().setParent(new ParentSpec.Node(parent)).setUser(USER).setMessage("sigs").setDate(WHEN)
                .addChange(new FileChange.Put(".hgsigs", FileContent.of(content), mode)).call().node();
    }

    private static byte[] armor(byte[] sig, String prefix) throws Exception {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes(prefix.getBytes(StandardCharsets.US_ASCII));
        try (ArmoredOutputStream a = new ArmoredOutputStream(o)) {
            a.write(sig);
        }
        return o.toByteArray();
    }

    @Test
    void bytesFromTheSignerAreStoredAsGivenAndNonSignaturesAreRefused() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (SigLab lab = new SigLab()) {
            Path r = lab.newRepo("g");
            var key = KeyForge.ring("k <k@example.test>", KeyForge.Sub.NONE);
            byte[] text = (lab.node0 + "\n").getBytes(StandardCharsets.US_ASCII);
            byte[] good = KeyForge.sign(key.signing(), 0, text);
            byte[] wrongText = KeyForge.sign(key.signing(), 0, "other\n".getBytes(StandardCharsets.US_ASCII));
            byte[] type10 = KeyForge.sign(key.signing(), 0x10, text);
            byte[] withTail = concat(good, new byte[] {9, 9, 9});
            byte[] two = concat(good, good);
            List<byte[]> accepted = List.of(good, wrongText, type10, withTail, two, armor(good, ""));
            String[] want = {"GOOD", "BAD", "UNSUPPORTED", "GOOD", "GOOD", "GOOD"};
            for (int i = 0; i < accepted.size(); i++) {
                Path ri = lab.newRepo("g" + i);
                try (Hg hgi = open(ri)) {
                    var res = hgi.sign().setParent(new ParentSpec.Node(tip(lab, ri))).setTargets(List.of(NodeId.fromHex(lab.node0)))
                            .setUser(USER).setDate(WHEN).setSignatures(List.of(accepted.get(i))).call();
                    String line = new String(cat(lab, ri, res.node().toHex(), ".hgsigs"), StandardCharsets.ISO_8859_1);
                    assertThat(line).as("case " + i).isEqualTo(lab.node0 + " 0 " + SigLab.b64(accepted.get(i)) + "\n");
                    // reading: judges the first signature and ignores the rest (if there are two signature packets, both)
                    List<SignatureEntry> read = lab.lib(ri, Instant.now(), List.of(key.pub()));
                    assertThat(read).as("case " + i).hasSize(i == 4 ? 2 : 1);
                    assertThat(read.get(0).status().name()).as("case " + i).isEqualTo(want[i]);
                }
            }
            try (Hg hg = open(r)) {
                NodeId parent = tip(lab, r);
                // if it is not a signature packet or what precedes is not a signature, nothing is written and the result is SIGNATURE
                NodeId before = tip(lab, r);
                List<byte[]> refused = new ArrayList<>(List.of(new byte[0], new byte[] {1, 2, 3, 4}, concat(new byte[] {7}, good),
                        armor(good, "  "), key.pub()));
                for (byte[] bad : refused) {
                    assertThatThrownBy(() -> hg.sign().setParent(new ParentSpec.Node(parent)).setTargets(List.of(NodeId.fromHex(lab.node0)))
                            .setUser(USER).setDate(WHEN).setSignatures(List.of(bad)).call()).isInstanceOfSatisfying(
                                    HgRejectedException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.SIGNATURE));
                }
                assertThatThrownBy(() -> hg.sign().setParent(new ParentSpec.Node(parent)).setTargets(List.of(NodeId.fromHex(lab.node0)))
                        .setUser(USER).setDate(WHEN).setSigner(t -> null).call()).isInstanceOfSatisfying(HgRejectedException.class,
                                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.SIGNATURE));
                assertThatThrownBy(() -> hg.sign().setParent(new ParentSpec.Node(parent)).setTargets(List.of(NodeId.fromHex(lab.node0)))
                        .setUser(USER).setDate(WHEN).setSigner(t -> {
                            throw new IllegalStateException("agent down");
                        }).call()).isInstanceOfSatisfying(HgRejectedException.class,
                                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.SIGNATURE));
                assertThat(tip(lab, r)).isEqualTo(before);
                assertThat(lab.hgOut(r, null, "verify", "-q")).isBlank();
            }
        }
    }

    @Test
    void parentHgsigsEndingsFlagsAndFoldersAreHandled() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (SigLab lab = new SigLab()) {
            var key = KeyForge.ring("k <k@example.test>", KeyForge.Sub.NONE);
            byte[] sig = KeyForge.sign(key.signing(), 0, (lab.node0 + "\n").getBytes(StandardCharsets.US_ASCII));
            String newLine = lab.node0 + " 0 " + SigLab.b64(sig) + "\n";
            Object[][] cases = {
                {"ends-with-crlf", "a 0 x\r\n".getBytes(StandardCharsets.ISO_8859_1), ""},
                {"ends-with-lone-cr", "a 0 x\r".getBytes(StandardCharsets.ISO_8859_1), "\n"},
                {"ends-without-newline", "a 0 x".getBytes(StandardCharsets.ISO_8859_1), "\n"},
                {"nul-and-non-utf8", new byte[] {0, (byte) 0xE9, '\n', (byte) 0xFF, 0}, "\n"},
                {"empty", new byte[0], ""},
            };
            for (Object[] c : cases) {
                Path r = lab.newRepo("p" + c[0]);
                try (Hg hg = open(r)) {
                    NodeId parent = commitSigs(hg, tip(lab, r), (byte[]) c[1], null);
                    var res = hg.sign().setParent(new ParentSpec.Node(parent)).setTargets(List.of(NodeId.fromHex(lab.node0)))
                            .setUser(USER).setDate(WHEN).setSignatures(List.of(sig)).call();
                    byte[] got = cat(lab, r, res.node().toHex(), ".hgsigs");
                    byte[] expected = concat(concat((byte[]) c[1], ((String) c[2]).getBytes(StandardCharsets.US_ASCII)),
                            newLine.getBytes(StandardCharsets.US_ASCII));
                    assertThat(got).as(c[0].toString()).isEqualTo(expected);
                }
                assertThat(lab.hgOut(r, null, "verify", "-q")).as(c[0].toString()).isBlank();
            }
            // the executable flag is kept (S-7)
            Path rx = lab.newRepo("exec");
            try (Hg hg = open(rx)) {
                NodeId parent = commitSigs(hg, tip(lab, rx), "a 0 x\n".getBytes(StandardCharsets.US_ASCII), FileMode.EXECUTABLE);
                var res = hg.sign().setParent(new ParentSpec.Node(parent)).setTargets(List.of(NodeId.fromHex(lab.node0))).setUser(USER)
                        .setDate(WHEN).setSignatures(List.of(sig)).call();
                assertThat(lab.hgOut(rx, null, "manifest", "-r", res.node().toHex(), "--debug")).contains("755 * .hgsigs");
            }
        }
    }

    /** S12 M-6: reading the signature list does not fail even when it overlaps a signing commit (a write), and every line read is a complete signature. */
    @Test
    void readingSignaturesWhileSignCommitsLandIsSafe() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (SigLab lab = new SigLab()) {
            Path r = lab.newRepo("rw");
            var key = KeyForge.ring("k <k@example.test>", KeyForge.Sub.NONE);
            byte[] sig = KeyForge.sign(key.signing(), 0, (lab.node0 + "\n").getBytes(StandardCharsets.US_ASCII));
            try (Hg writer = open(r)) {
                ExecutorService pool = Executors.newFixedThreadPool(3);
                var done = new java.util.concurrent.atomic.AtomicBoolean();
                List<Future<Integer>> readers = new ArrayList<>();
                for (int i = 0; i < 3; i++) {
                    readers.add(pool.submit(() -> {
                        int reads = 0;
                        do {
                            try (Hg reader = open(r); var c = reader.signatures().setKeys(List.of(key.pub()))
                                    .setNow(Instant.now()).setListing(io.github.search5.hg4j.api.SignaturesCommand.Listing.ALL_ENTRIES).call()) {
                                for (var e : c) {
                                    assertThat(e.status().name()).isEqualTo("GOOD");
                                }
                            }
                            reads++;
                        } while (!done.get());
                        return reads;
                    }));
                }
                try {
                    for (int i = 0; i < 15; i++) {
                        writer.sign().setTargets(List.of(NodeId.fromHex(lab.node0))).setSignatures(List.of(sig))
                                .setParent(new ParentSpec.Branch(new io.github.search5.hg4j.BranchName("default")))
                                .setUser(new io.github.search5.hg4j.HgUser("t <t@x>")).call();
                    }
                } finally {
                    done.set(true);
                    pool.shutdown();
                }
                for (Future<Integer> f : readers) {
                    assertThat(f.get()).isPositive();
                }
            }
        }
    }

    @Test
    void severalSignCommitsOnTheSameParentAllLandAndAreAllRead() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (SigLab lab = new SigLab()) {
            Path r = lab.newRepo("race");
            var key = KeyForge.ring("k <k@example.test>", KeyForge.Sub.NONE);
            byte[] sig0 = KeyForge.sign(key.signing(), 0, (lab.node0 + "\n").getBytes(StandardCharsets.US_ASCII));
            byte[] sig1 = KeyForge.sign(key.signing(), 0, (lab.node1 + "\n").getBytes(StandardCharsets.US_ASCII));
            int n = 6;
            try (Hg hg = open(r)) {
                NodeId parent = tip(lab, r);
                ExecutorService pool = Executors.newFixedThreadPool(n);
                CountDownLatch go = new CountDownLatch(1);
                List<Future<NodeId>> fs = new ArrayList<>();
                for (int i = 0; i < n; i++) {
                    int k = i;
                    fs.add(pool.submit(() -> {
                        go.await();
                        boolean even = k % 2 == 0;
                        return hg.sign().setParent(new ParentSpec.Node(parent)).setTargets(List.of(NodeId.fromHex(even ? lab.node0 : lab.node1)))
                                .setUser(new HgUser("u" + k + " <u@example.test>")).setDate(WHEN).setSignatures(List.of(even ? sig0 : sig1))
                                .call().node();
                    }));
                }
                go.countDown();
                List<NodeId> nodes = new ArrayList<>();
                for (Future<NodeId> f : fs) {
                    nodes.add(f.get());
                }
                pool.shutdown();
                assertThat(nodes).doesNotHaveDuplicates();
                assertThat(lab.hgOut(r, null, "verify", "-q")).isBlank();
                // three signatures with the same target and the same content merge into one filelog revision, while the two groups of different content (three each) leave two heads. Reading reads both (R-1)
                List<SignatureEntry> read = lab.lib(r, Instant.now(), List.of(key.pub()));
                assertThat(read).hasSize(2);
                assertThat(read).extracting(SignatureEntry::targetNode).containsExactlyInAnyOrder(lab.node0, lab.node1);
                assertThat(read).allMatch(e -> e.status() == SignatureEntry.Status.GOOD);
                // signing concurrently the same bookmark with the same expectation lets only one succeed (S14 C-23)
                var first = hg.sign().setParent(new ParentSpec.Node(parent)).setTargets(List.of(NodeId.fromHex(lab.node1)))
                        .setUser(USER).setDate(WHEN).setBookmark("main", new BookmarkExpectation.Absent()).setSignatures(List.of(sig1)).call();
                ExecutorService pool2 = Executors.newFixedThreadPool(n);
                CountDownLatch go2 = new CountDownLatch(1);
                List<Future<Boolean>> fs2 = new ArrayList<>();
                for (int i = 0; i < n; i++) {
                    int k = i;
                    fs2.add(pool2.submit(() -> {
                        go2.await();
                        try {
                            hg.sign().setParent(new ParentSpec.Bookmark("main")).setBookmark("main", new BookmarkExpectation.At(first.node()))
                                    .setTargets(List.of(NodeId.fromHex(lab.node0))).setUser(new HgUser("b" + k + " <b@example.test>"))
                                    .setDate(WHEN).setSignatures(List.of(sig0)).call();
                            return true;
                        } catch (HgRejectedException e) {
                            assertThat(e.kind()).isEqualTo(HgErrorKind.CONCURRENT);
                            return false;
                        }
                    }));
                }
                go2.countDown();
                int okCount = 0;
                for (Future<Boolean> f : fs2) {
                    okCount += f.get() ? 1 : 0;
                }
                pool2.shutdown();
                assertThat(okCount).isEqualTo(1);
                assertThat(lab.hgOut(r, null, "verify", "-q")).isBlank();
            }
        }
    }

    @Test
    void concurrentLocalSignaturesAreAllAppendedIntactAndSymlinkIsRefused() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (SigLab lab = new SigLab()) {
            Path r = lab.newRepo("loc");
            var key = KeyForge.ring("k <k@example.test>", KeyForge.Sub.NONE);
            byte[] sig = KeyForge.sign(key.signing(), 0, (lab.node0 + "\n").getBytes(StandardCharsets.US_ASCII));
            int n = 8;
            try (Hg hg = open(r)) {
                ExecutorService pool = Executors.newFixedThreadPool(n);
                CountDownLatch go = new CountDownLatch(1);
                List<Future<?>> fs = new ArrayList<>();
                for (int i = 0; i < n; i++) {
                    fs.add(pool.submit(() -> {
                        go.await();
                        return hg.sign().setLocal(true).setTargets(List.of(NodeId.fromHex(lab.node0), NodeId.fromHex(lab.node0)))
                                .setSignatures(List.of(sig, sig)).call();
                    }));
                }
                go.countDown();
                for (Future<?> f : fs) {
                    f.get();
                }
                pool.shutdown();
                String local = Files.readString(r.resolve(".hg/localsigs"), StandardCharsets.ISO_8859_1);
                String line = lab.node0 + " 0 " + SigLab.b64(sig) + "\n";
                assertThat(local).isEqualTo(line.repeat(2 * n));
                // a symlink is rejected and the file outside is left as is (hg follows it and writes outside)
                Path outside = lab.root.resolve("outside");
                Files.writeString(outside, "keep\n");
                Files.delete(r.resolve(".hg/localsigs"));
                Files.createSymbolicLink(r.resolve(".hg/localsigs"), outside);
                assertThatThrownBy(() -> hg.sign().setLocal(true).setTargets(List.of(NodeId.fromHex(lab.node0)))
                        .setSignatures(List.of(sig)).call()).isInstanceOfSatisfying(HgRejectedException.class,
                                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.SYMLINK));
                assertThat(Files.readString(outside)).isEqualTo("keep\n");
                // if the previous content ends with \r a newline is inserted first (hg appends as is and ruins two lines)
                Files.delete(r.resolve(".hg/localsigs"));
                Files.writeString(r.resolve(".hg/localsigs"), "abc\r", StandardCharsets.ISO_8859_1);
                hg.sign().setLocal(true).setTargets(List.of(NodeId.fromHex(lab.node0))).setSignatures(List.of(sig)).call();
                assertThat(Files.readString(r.resolve(".hg/localsigs"), StandardCharsets.ISO_8859_1)).isEqualTo("abc\r\n" + line);
            }
        }
    }

    @Test
    void aFolderNamedHgsigsInTheParentTreeIsRefused() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (SigLab lab = new SigLab()) {
            Path r = lab.newRepo("dir");
            var key = KeyForge.ring("k <k@example.test>", KeyForge.Sub.NONE);
            byte[] sig = KeyForge.sign(key.signing(), 0, (lab.node0 + "\n").getBytes(StandardCharsets.US_ASCII));
            try (Hg hg = open(r)) {
                NodeId parent = hg.commit().setParent(new ParentSpec.Node(tip(lab, r))).setUser(USER).setMessage("dir").setDate(WHEN)
                        .addChange(new FileChange.Put(".hgsigs/x", FileContent.of(new byte[] {'x'}), null)).call().node();
                // a parent that has a directory .hgsigs: a file and a directory cannot share the name, so it is rejected and nothing is written (same as S14 T-6f)
                assertThatThrownBy(() -> hg.sign().setParent(new ParentSpec.Node(parent)).setTargets(List.of(NodeId.fromHex(lab.node0)))
                        .setUser(USER).setDate(WHEN).setSignatures(List.of(sig)).call()).isInstanceOf(HgRejectedException.class)
                                .hasMessageContaining("share a name");
                assertThat(tip(lab, r)).isEqualTo(parent);
            }
            assertThat(lab.hgOut(r, null, "verify", "-q")).isBlank();
        }
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] o = java.util.Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, o, a.length, b.length);
        return o;
    }
}
