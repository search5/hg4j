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
package io.github.search5.hg4j.dockerenv;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.archive.TarWriter;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Size tests that cost disk and time rather than containers (enabled with the same environment variable): receiving a changegroup
 * revision chunk that reaches 2 GiB with {@code -Xmx256m}, refusing a delta whose expanded text exceeds 2 GiB, and GNU tar reading a
 * tar member larger than 8 GiB.
 */
@Tag("heavy")
class BigSizeEnvTest {
    private static final byte[] NULL = new byte[20];
    private static final int ZEROS = 1 << 20;

    private static byte[] node(byte[] p1, byte[] p2, byte[] text, long zeros) throws Exception {
        MessageDigest d = MessageDigest.getInstance("SHA-1");
        boolean swap = java.util.Arrays.compareUnsigned(p1, p2) > 0;
        d.update(swap ? p2 : p1);
        d.update(swap ? p1 : p2);
        d.update(text);
        byte[] z = new byte[ZEROS];
        for (long left = zeros; left > 0; left -= z.length) {
            d.update(z, 0, (int) Math.min(left, z.length));
        }
        return d.digest();
    }

    /** A changegroup 01 chunk: one hunk that replaces the {@code start}..{@code end} range of the p1 text with {@code data} (or {@code zeros} zero bytes). */
    private static void chunk(DataOutputStream out, byte[] node, byte[] p1, byte[] cs, int start, int end, byte[] data, long zeros)
            throws IOException {
        long n = data.length + zeros;
        out.writeInt(Math.toIntExact(4 + 80 + 12 + n));
        out.write(node);
        out.write(p1);
        out.write(NULL);
        out.write(cs);
        out.writeInt(start);
        out.writeInt(end);
        out.writeInt((int) n);
        out.write(data);
        byte[] z = new byte[ZEROS];
        for (long left = zeros; left > 0; left -= z.length) {
            out.write(z, 0, (int) Math.min(left, z.length));
        }
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /** A commit that adds {@code big} ({@code first} zero bytes) and, if {@code more > 0}, a second commit that appends zero bytes. */
    private static void bundle(Path file, long first, long more) throws Exception {
        byte[] f1 = node(NULL, NULL, new byte[0], first);
        byte[] f2 = more > 0 ? node(f1, NULL, new byte[0], first + more) : null;
        byte[] m1text = bytes("big\0" + HexFormat.of().formatHex(f1) + "\n");
        byte[] m1 = node(NULL, NULL, m1text, 0);
        byte[] c1text = bytes(HexFormat.of().formatHex(m1) + "\nt\n0 0\nbig\n\none");
        byte[] c1 = node(NULL, NULL, c1text, 0);
        byte[] m2text = null;
        byte[] m2 = null;
        byte[] c2text = null;
        byte[] c2 = null;
        if (f2 != null) {
            m2text = bytes("big\0" + HexFormat.of().formatHex(f2) + "\n");
            m2 = node(m1, NULL, m2text, 0);
            c2text = bytes(HexFormat.of().formatHex(m2) + "\nt\n0 0\nbig\n\ntwo");
            c2 = node(c1, NULL, c2text, 0);
        }
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(file), 1 << 20))) {
            out.write(bytes("HG10UN"));
            chunk(out, c1, NULL, c1, 0, 0, c1text, 0);
            if (c2 != null) {
                chunk(out, c2, c1, c2, 0, c1text.length, c2text, 0);
            }
            out.writeInt(0);
            chunk(out, m1, NULL, c1, 0, 0, m1text, 0);
            if (m2 != null) {
                chunk(out, m2, m1, c2, 0, m1text.length, m2text, 0);
            }
            out.writeInt(0);
            out.writeInt(4 + 3);
            out.write(bytes("big"));
            chunk(out, f1, NULL, c1, 0, 0, new byte[0], first);
            if (f2 != null) {
                chunk(out, f2, f1, c2, (int) first, (int) first, new byte[0], more);
            }
            out.writeInt(0);
            out.writeInt(0);
        }
    }

    private static String apply(Path repo, Path bundle) throws Exception {
        Hg.init().setDirectory(repo).call().close();
        long t = System.nanoTime();
        try (Hg h = Hg.open(repo)) {
            h.unbundle().setSource(bundle).call();
            return "OK " + (System.nanoTime() - t) / 1_000_000_000 + "s";
        } catch (HgException e) {
            return e.kind() + " " + e.getMessage();
        }
    }

    @Test
    void aRevisionChunkJustBelowTwoGiBIsAppliedWithASmallHeap() throws Exception {
        DockerEnv.assume();
        Path work = DockerEnv.workDir("big2g");
        try {
            long size = Integer.MAX_VALUE - 200L; // nearly the maximum that fits in the chunk length field (i32)
            bundle(work.resolve("b.hg"), size, 0);
            String r = apply(work.resolve("r"), work.resolve("b.hg"));
            System.out.println("BIG 2GiB chunk: " + r);
            assertThat(r).startsWith("OK");
            try (Hg h = Hg.open(work.resolve("r"))) {
                long n = 0;
                byte[] buf = new byte[ZEROS];
                try (InputStream in = h.cat().setRevision(new RevisionSelector.Rev(0)).setPath("big").openStream()) {
                    for (int k; (k = in.read(buf)) >= 0;) {
                        n += k;
                    }
                }
                assertThat(n).isEqualTo(size);
            }
        } finally {
            DockerEnv.delete(work);
        }
    }

    @Test
    void aSmallEnoughChunkWhoseTextPassesTwoGiBIsRefusedAndNothingIsLeft() throws Exception {
        DockerEnv.assume();
        Path work = DockerEnv.workDir("big2g");
        try {
            bundle(work.resolve("b.hg"), 1_300_000_000L, 900_000_000L);
            String r = apply(work.resolve("r"), work.resolve("b.hg"));
            System.out.println("BIG text over 2GiB: " + r);
            assertThat(r).doesNotStartWith("OK");
            try (Hg h = Hg.open(work.resolve("r"))) {
                assertThat(h.verify().call().changesets()).isZero();
                assertThat(h.health().call().interrupted()).isFalse();
            }
            Path index = work.resolve("r/.hg/store/00changelog.i");
            assertThat(Files.exists(index) ? Files.size(index) : 0).isZero();
            assertThat(work.resolve("r/.hg/store/data/big.i")).doesNotExist();
        } finally {
            DockerEnv.delete(work);
        }
    }

    @Test
    void aTarMemberOverEightGiBIsReadByGnuTar() throws Exception {
        DockerEnv.assume();
        Path work = DockerEnv.workDir("bigtar");
        try {
            long size = (8L << 30) + 12345;
            Path list = work.resolve("list");
            Process tar = new ProcessBuilder("tar", "-tvf", "-").redirectOutput(list.toFile()).redirectErrorStream(true).start();
            try (OutputStream out = new BufferedOutputStream(tar.getOutputStream(), 1 << 20)) {
                TarWriter w = new TarWriter(out);
                w.fileHeader(bytes("big"), size, 0644, 0);
                OutputStream c = w.content();
                byte[] z = new byte[ZEROS];
                for (long left = size; left > 0; left -= z.length) {
                    c.write(z, 0, (int) Math.min(left, z.length));
                }
                w.endContent(size);
                w.fileHeader(bytes("after"), 3, 0644, 0);
                w.content().write(bytes("end"));
                w.endContent(3);
                w.finish();
            }
            assertThat(tar.waitFor(300, TimeUnit.SECONDS)).isTrue();
            String got = Files.readString(list);
            System.out.println("BIG tar: " + got);
            assertThat(tar.exitValue()).isZero();
            assertThat(got).contains(Long.toString(size)).contains("after");
        } finally {
            DockerEnv.delete(work);
        }
    }
}
