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
package io.github.search5.hg4j.internal.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Rebuilding the fncache (S15 A-1) when the history contains abnormal file names (R3b2-44, high risk). The same repository copy is
 * rebuilt by the real hg 7.2 {@code debugrebuildfncache} and by this library, and the resulting fncache contents must match. Observed
 * hg behavior: lines for empty components and absolute paths are added as they are, {@code .} and {@code ..} components are not added,
 * lines are added even where a directory occupies the revlog path, and a name containing NUL makes hg exit abnormally. The history is
 * written by hand as raw changelog and manifest revlogs because hg itself would never commit such names. Skipped without hg.
 */
class RebuildFncacheBadNamesTest {
    private static byte[] node(byte[] p1, byte[] p2, byte[] text) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        if (Arrays.compareUnsigned(p1, p2) <= 0) {
            md.update(p1);
            md.update(p2);
        } else {
            md.update(p2);
            md.update(p1);
        }
        md.update(text);
        return md.digest();
    }

    /** Builds a one-revision, uncompressed, inline revlog for {@code text}. Returns {file bytes, node}. */
    private static byte[][] oneRevlog(byte[] text) throws Exception {
        byte[] n = node(new byte[20], new byte[20], text);
        ByteBuffer b = ByteBuffer.allocate(64 + 1 + text.length);
        b.putInt(0x00010001).putInt(0); // version 1 with the inline flag, then the remaining 4 offset bytes
        b.putInt(1 + text.length).putInt(text.length).putInt(0).putInt(0).putInt(-1).putInt(-1);
        b.put(n).put(new byte[12]);
        b.put((byte) 'u').put(text);
        return new byte[][] {b.array(), n};
    }

    private static Path repo(Path dir, List<String> names) throws Exception {
        TestHg.Out o = TestHg.run(dir, "init", "r");
        assertThat(o.rc()).as(o.out()).isZero();
        Path store = dir.resolve("r/.hg/store");
        List<byte[]> sorted = new ArrayList<>();
        for (String n : names) {
            sorted.add(n.getBytes(StandardCharsets.ISO_8859_1));
        }
        sorted.sort(Comparator.comparing((byte[] x) -> x, Arrays::compareUnsigned));
        java.io.ByteArrayOutputStream mf = new java.io.ByteArrayOutputStream();
        java.io.ByteArrayOutputStream files = new java.io.ByteArrayOutputStream();
        for (byte[] n : sorted) {
            mf.writeBytes(n);
            mf.write(0);
            mf.writeBytes("11".repeat(20).getBytes(StandardCharsets.US_ASCII));
            mf.write('\n');
            files.writeBytes(n);
            files.write('\n');
        }
        byte[][] m = oneRevlog(mf.toByteArray());
        Files.write(store.resolve("00manifest.i"), m[0]);
        java.io.ByteArrayOutputStream cs = new java.io.ByteArrayOutputStream();
        cs.writeBytes((java.util.HexFormat.of().formatHex(m[1]) + "\nt\n0 0\n").getBytes(StandardCharsets.US_ASCII));
        cs.writeBytes(files.toByteArray());
        cs.writeBytes("\nmsg".getBytes(StandardCharsets.US_ASCII));
        Files.write(store.resolve("00changelog.i"), oneRevlog(cs.toByteArray())[0]);
        Files.write(store.resolve("fncache"), new byte[0]);
        for (String n : names) {
            if (n.indexOf('\0') >= 0) {
                continue;
            }
            Path p = store.resolve("data").resolve(("data/" + n.replaceFirst("^/+", "") + ".i").substring(5));
            Files.createDirectories(p.getParent());
            Files.write(p, new byte[0]);
        }
        return dir.resolve("r");
    }

    private static void copy(Path from, Path to) throws Exception {
        try (var w = Files.walk(from)) {
            for (Path p : (Iterable<Path>) w::iterator) {
                Path t = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(t);
                } else {
                    Files.copy(p, t, java.nio.file.LinkOption.NOFOLLOW_LINKS, java.nio.file.StandardCopyOption.COPY_ATTRIBUTES);
                }
            }
        }
    }

    private static String sortedLines(String fncache) {
        return String.join("\n", fncache.lines().sorted().toList());
    }

    private interface Prep {
        void run(Path store) throws Exception;
    }

    /** Rebuilds the fncache of two identical copies of a repository, one with hg and one with this library; returns {hg result, library result}. */
    private static String[] both(String tag, List<String> names, Prep prep) throws Exception {
        Path work = SafeFiles.newTempDir("rbn");
        try {
            Path a = repo(Files.createDirectory(work.resolve("a")), names);
            if (prep != null) {
                prep.run(a.resolve(".hg/store"));
            }
            Path b = Files.createDirectory(work.resolve("b")).resolve("r");
            copy(a, Files.createDirectory(b));
            TestHg.Out o = TestHg.run(a, "debugrebuildfncache");
            String hgOut = Files.readString(a.resolve(".hg/store/fncache"), StandardCharsets.ISO_8859_1);
            assertThat(o.rc()).as(tag + " hg: " + o.out()).isZero();
            try (Hg hg = Hg.open(b)) {
                hg.rebuildFncache().call();
            }
            // hg writes lines in set order, which can vary between runs, so only the sorted set of lines is compared
            return new String[] {sortedLines(hgOut), sortedLines(Files.readString(b.resolve(".hg/store/fncache"), StandardCharsets.ISO_8859_1))};
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 빈_조각과_절대_경로와_점_조각의_줄이_실제_hg_와_같다() throws Exception {
        assumeTrue(TestHg.available());
        String[] r = both("dots", List.of("ok", "a//b", "/abs/x", "a/../b", "./x", "z/./y"), null);
        assertThat(r[1]).isEqualTo(r[0]);
        assertThat(r[1]).contains("data/ok.i").doesNotContain("..").doesNotContain("data/./x");
    }

    @Test
    void 디렉터리나_링크가_있는_자리의_줄도_실제_hg_와_같다() throws Exception {
        assumeTrue(TestHg.available());
        String[] r = both("dir", List.of("d", "s", "ok"), store -> {
            Files.delete(store.resolve("data/d.i"));
            Files.createDirectory(store.resolve("data/d.i"));
            Files.delete(store.resolve("data/s.i"));
            Files.createSymbolicLink(store.resolve("data/s.i"), Path.of("/etc/hostname"));
        });
        assertThat(r[1]).isEqualTo(r[0]);
    }

    @Test
    void NUL_이_든_이름은_죽지_않고_건너뛴다() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("rbn0");
        try {
            Path r = repo(Files.createDirectory(work.resolve("a")), List.of("ok", "x\0y"));
            try (Hg hg = Hg.open(r)) {
                hg.rebuildFncache().call(); // hg dies with a Python exception here ({@code stat: embedded null character}); this library deliberately does not imitate that (S15 V-6)
            }
            assertThat(Files.readString(r.resolve(".hg/store/fncache"))).isEqualTo("data/ok.i\n");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
