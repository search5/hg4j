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
import io.github.search5.hg4j.internal.revlog.NodeHash;
import io.github.search5.hg4j.internal.revlog.Revlog;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import vectors.SafeFiles;

/**
 * Receives several revisions of one filelog in a single transaction where a later revision is large (over 32 MiB goes through the streaming path, over 8 MiB
 * through the spool-to-file path). Real {@code hg verify} and the library's reads must read the result the same way, and abort, recover after a crash and rollback must restore the original bytes.
 */
@Tag("heavy")
class LargeAfterSmallReceiveHeavyTest {
    private static final int MIB = 1 << 20;

    private Path dir;

    @BeforeEach
    void setUp() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        dir = SafeFiles.newTempDir("las-");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (dir != null) {
            SafeFiles.deleteTree(dir);
        }
    }

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    /** With {@code random} the bytes are incompressible, otherwise lines that compress well. A later revision of the same size differs only in a few bytes in the middle. */
    private static byte[] content(String kind, int size, int version) {
        byte[] b = new byte[size];
        if (kind.equals("random")) {
            new Random(size).nextBytes(b);
            b[0] = 'r';
        } else {
            for (int i = 0; i < size; i++) {
                b[i] = i % 64 == 63 ? (byte) '\n' : (byte) ('a' + (i / 64) % 7);
            }
        }
        byte[] mark = ("version " + version + "\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(mark, 0, b, size / 2, Math.min(mark.length, size - size / 2));
        return b;
    }

    private Path hgInit(String name) throws Exception {
        Path r = dir.resolve(name);
        TestHg.Out o = TestHg.run(dir, "init", r.toString(), "--config", "format.use-persistent-nodemap=false");
        assertThat(o.rc()).as(o.out()).isZero();
        return r;
    }

    private static void hg(Path repo, String... args) throws Exception {
        TestHg.Out o = TestHg.run(repo, args);
        assertThat(o.rc()).as(String.join(" ", args) + "\n" + o.out()).isZero();
    }

    /** The full bundle of the original that commits file {@code f} in turn with the given sizes, plus a bundle of only the first {@code base} of them. */
    private Path[] source(String kind, List<Integer> sizes, int base) throws Exception {
        Path src = hgInit("src");
        for (int i = 0; i < sizes.size(); i++) {
            Files.write(src.resolve("f"), content(kind, sizes.get(i), i));
            hg(src, "commit", "-qAm", "c" + i, "-d", i + " 0");
        }
        Path all = dir.resolve("all.hg");
        hg(src, "bundle", "-q", "-a", "-t", "none-v2", all.toString());
        Path first = dir.resolve("base.hg");
        if (base > 0) {
            hg(src, "bundle", "-q", "--base", "null", "-r", Integer.toString(base - 1), "-t", "none-v2", first.toString());
        }
        Files.delete(src.resolve("f"));
        return new Path[] {all, first};
    }

    static Map<String, String> state(Path repo) throws Exception {
        Path hg = repo.resolve(".hg");
        Map<String, String> m = new TreeMap<>();
        try (Stream<Path> s = Files.walk(hg)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                String rel = hg.relativize(p).toString();
                if (Files.isSymbolicLink(p) || !Files.isRegularFile(p) || rel.startsWith("cache") || rel.startsWith("wcache")
                        || rel.startsWith("crash") || rel.contains("undo") || rel.contains("journal") || rel.equals("hgrc")
                        || rel.equals("last-message.txt") || Files.size(p) == 0) {
                    continue;
                }
                m.put(rel, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p))));
            }
        }
        return m;
    }

    private static void verify(Path repo) throws Exception {
        TestHg.Out v = TestHg.run(repo, "verify", "-q");
        assertThat(v.rc()).as(v.out()).isZero();
        assertThat(v.out()).doesNotContain("warning");
    }

    /** Library read: the stored text of every revision matches its node. */
    private static void readAll(Path repo, int revisions) throws IOException {
        Path index = repo.resolve(".hg/store/data/f.i");
        Revlog r = Revlog.open(index, repo.resolve(".hg/store/data/f.d"));
        assertThat(r.count()).isEqualTo(revisions);
        for (int i = 0; i < r.count(); i++) {
            byte[] p1 = i == 0 ? new byte[20] : r.node(i - 1);
            assertThat(NodeHash.of(p1, new byte[20], r.rawText(i))).as("rev %d", i).isEqualTo(r.node(i));
        }
    }

    private static List<Integer> sizes(String spec) {
        List<Integer> out = new ArrayList<>();
        for (String s : spec.split(" ")) {
            int unit = s.endsWith("M") ? MIB : 1024;
            out.add(Integer.parseInt(s.substring(0, s.length() - 1)) * unit);
        }
        return out;
    }

    @ParameterizedTest(name = "{0} {1} base={2}")
    @CsvSource({
        // new revlog: a small revision followed by one over 32 MiB
        "random, 1K 33M, 0",
        "text,   1K 33M, 0",
        "random, 1K 33M 33M, 0",
        // second revision of medium size (over the inline limit), then large revisions on the file path (reading the base after the switch to split storage)
        "random, 1K 200K 9M 9M, 0",
        "text,   1K 33M 33M, 0",
        "random, 33M 1K 33M, 0",
        "random, 1K 200K, 0",
        // receive into an existing inline revlog
        "random, 1K 2K 33M 33M, 1",
    })
    void unbundleThenVerifyRollbackAbortAndRecover(String kind, String spec, int base) throws Exception {
        List<Integer> sizes = sizes(spec);
        Path[] bundles = source(kind, sizes, base);
        Path dst = hgInit("dst");
        if (base > 0) {
            try (Hg h = Hg.open(dst, options())) {
                h.unbundle().setSource(bundles[1]).call();
            }
        }
        Map<String, String> before = state(dst);

        // leave the state of a crash just before close, then reject
        Files.writeString(dst.resolve(".hg/hgrc"),
                "[hooks]\npretxnchangegroup = cp -a \"$PWD\" \"$PWD.crash\"; exit 1\n");
        try (Hg h = Hg.open(dst, options())) {
            org.assertj.core.api.Assertions
                    .assertThatThrownBy(() -> h.unbundle().setSource(bundles[0]).call())
                    .isInstanceOf(io.github.search5.hg4j.errors.HgRejectedException.class);
        }
        Files.delete(dst.resolve(".hg/hgrc"));
        assertThat(state(dst)).as("중단 뒤").isEqualTo(before);

        Path crash = dir.resolve("dst.crash");
        assertThat(crash.resolve(".hg/store/journal")).exists();
        Files.delete(crash.resolve(".hg/hgrc"));
        Files.deleteIfExists(crash.resolve(".hg/store/lock"));
        Files.deleteIfExists(crash.resolve(".hg/wlock"));
        Path crash2 = dir.resolve("dst.crash2");
        copy(crash, crash2);
        hg(crash, "recover", "--no-verify");
        assertThat(state(crash)).as("실제 hg recover").isEqualTo(before);
        try (Hg h = Hg.open(crash2, options())) {
            h.recover().call();
        }
        assertThat(state(crash2)).as("라이브러리 recover").isEqualTo(before);

        try (Hg h = Hg.open(dst, options())) {
            h.unbundle().setSource(bundles[0]).call();
        }
        verify(dst);
        readAll(dst, sizes.size());
        Path back = dir.resolve("dst.back");
        copy(dst, back);
        try (Hg h = Hg.open(dst, options())) {
            assertThat(h.rollback().call().applied()).isTrue();
        }
        assertThat(state(dst)).as("라이브러리 rollback").isEqualTo(before);
        hg(back, "rollback", "-f");
        assertThat(state(back)).as("실제 hg rollback").isEqualTo(before);
    }

    private static void copy(Path from, Path to) throws IOException {
        try (Stream<Path> s = Files.walk(from)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                Path d = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(d);
                } else {
                    Files.copy(p, d);
                }
            }
        }
    }
}
