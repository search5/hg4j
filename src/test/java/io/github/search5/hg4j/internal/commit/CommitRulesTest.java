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
package io.github.search5.hg4j.internal.commit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.write.BookmarkExpectation;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S14 rules that have no reference vectors: paths containing ignorable Unicode characters, concurrent requests, cancellation, the {@code hgtagsLineMaxBytes} limit, and large files (tagged {@code heavy}). */
class CommitRulesTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static Hg newRepo(Path dir) throws Exception {
        return Hg.init().setDirectory(dir).setOptions(options()).call();
    }

    private static FileContent text(String s) {
        return FileContent.of(s.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void 무시되는_유니코드_문자가_낀_dot_hg_경로를_거절한다() throws Exception {
        Path work = SafeFiles.newTempDir("cr");
        try (Hg hg = newRepo(work.resolve("r"))) {
            int[] ignorable = {0x200C, 0x200D, 0x200E, 0x200F, 0x202A, 0x202B, 0x202C, 0x202D, 0x202E, 0x206A, 0x206B, 0x206C,
                0x206D, 0x206E, 0x206F, 0xFEFF};
            for (int cp : ignorable) {
                String c = new String(Character.toChars(cp));
                for (String path : new String[] {c + ".hg/x", ".h" + c + "g/x", ".hg" + c + "/x"}) {
                    assertThatThrownBy(() -> hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("m").setDate(WHEN)
                            .addChange(new FileChange.Put(path, text("x"), null)).call()).as(Integer.toHexString(cp) + " " + path)
                            .isInstanceOfSatisfying(HgRejectedException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.PATH));
                }
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 같은_기대_bookmark_의_동시_요청은_하나만_성공한다() throws Exception {
        Path work = SafeFiles.newTempDir("cr");
        try (Hg hg = newRepo(work.resolve("r"))) {
            var first = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("first").setDate(WHEN)
                    .setBookmark("main", new BookmarkExpectation.Absent()).addChange(new FileChange.Put("a", text("a"), null)).call();
            int n = 6;
            ExecutorService pool = Executors.newFixedThreadPool(n);
            CountDownLatch go = new CountDownLatch(1);
            try {
                List<Future<Boolean>> fs = new java.util.ArrayList<>();
                for (int i = 0; i < n; i++) {
                    int k = i;
                    Callable<Boolean> c = () -> {
                        go.await();
                        try {
                            hg.commit().setParent(new ParentSpec.Bookmark("main")).setBookmark("main", new BookmarkExpectation.At(first.node()))
                                    .setUser(USER).setMessage("c" + k).setDate(WHEN)
                                    .addChange(new FileChange.Put("f" + k, text("v" + k), null)).call();
                            return true;
                        } catch (HgRejectedException e) {
                            assertThat(e.kind()).isEqualTo(HgErrorKind.CONCURRENT);
                            return false;
                        }
                    };
                    fs.add(pool.submit(c));
                }
                go.countDown();
                int ok = 0;
                for (Future<Boolean> f : fs) {
                    ok += f.get() ? 1 : 0;
                }
                assertThat(ok).isEqualTo(1);
            } finally {
                pool.shutdownNow();
            }
            assertThat(hg.verify().call().ok()).isTrue();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 취소하면_저장소가_바뀌지_않고_잠금과_임시_파일이_남지_않는다() throws Exception {
        Path work = SafeFiles.newTempDir("cr");
        try (Hg hg = newRepo(work.resolve("r"))) {
            assertThatThrownBy(() -> hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("m").setDate(WHEN)
                    .setProgressMonitor(() -> true).addChange(new FileChange.Put("a", text("a"), null)).call())
                    .isInstanceOf(HgCancelledException.class);
            assertThat(Files.exists(work.resolve("r/.hg/store/lock"), java.nio.file.LinkOption.NOFOLLOW_LINKS)).isFalse();
            assertThat(Files.exists(work.resolve("r/.hg/store/journal"))).isFalse();
            assertThat(hg.verify().call().changesets()).isZero();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** Commits a 384 MiB file by streaming it under {@code -Xmx256m}; a second commit that appends 7 bytes is stored as a delta (M-1, M-2, reference vectors big-file and big-delta). Needs hg for the final {@code verify}. */
    @Test
    @Tag("heavy")
    void 큰_파일_커밋은_힙에_올리지_않고_delta_로_저장한다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("crh");
        try (Hg hg = newRepo(work.resolve("r"))) {
            long size = 384L << 20;
            var one = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("big").setDate(WHEN)
                    .addChange(new FileChange.Put("big.bin", generated(size, false), null)).call();
            long before = storeSize(work.resolve("r/.hg/store"));
            var two = hg.commit().setParent(new ParentSpec.Node(one.node())).setUser(USER).setMessage("big2").setDate(WHEN)
                    .addChange(new FileChange.Put("big.bin", generated(size, true), null)).call();
            assertThat(two.node()).isNotEqualTo(NodeId.zero());
            assertThat(storeSize(work.resolve("r/.hg/store")) - before).isLessThan(1 << 20);
            TestHg.Out v = TestHg.run(work.resolve("r"), "verify", "-q");
            assertThat(v.rc()).as(v.out()).isZero();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static Hg newRepo(Path dir, long hgtagsLineMax) throws Exception {
        return Hg.init().setDirectory(dir).setOptions(OpenOptions.defaults().environment(HgEnvironment.builder()
                .limits(io.github.search5.hg4j.HgLimits.builder().hgtagsLineMaxBytes(hgtagsLineMax).build())
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build())).call();
    }

    /** When the application sets {@code hgtagsLineMaxBytes}, a tag name whose new {@code .hgtags} line (newline included) would exceed the limit is rejected with {@code TAGNAME} (S14 D-10); a line of exactly the limit is accepted. */
    @Test
    void hgtagsLineMaxBytes_는_만들_줄의_길이_상한이다() throws Exception {
        Path work = SafeFiles.newTempDir("crl");
        try {
            for (long limit : new long[] {60, 1 << 20}) {
                try (Hg hg = newRepo(work.resolve("r" + limit), limit)) {
                    var base = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("base").setDate(WHEN)
                            .addChange(new FileChange.Put("a", text("a"), null)).call();
                    // A line is `<40-character node> <name>\n`, so an 18-character name gives exactly 60 bytes
                    var ok = hg.tag().setParent(new ParentSpec.Node(base.node())).setNames(List.of("n".repeat(18))).setUser(USER)
                            .setDate(WHEN).call();
                    assertThat(ok.node()).isNotEqualTo(NodeId.zero());
                    var cmd = hg.tag().setParent(new ParentSpec.Node(ok.node())).setNames(List.of("m".repeat(19))).setUser(USER)
                            .setDate(WHEN);
                    if (limit == 60) {
                        assertThatThrownBy(cmd::call).isInstanceOfSatisfying(HgRejectedException.class,
                                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.TAGNAME));
                    } else {
                        assertThat(cmd.call().node()).isNotEqualTo(NodeId.zero());
                    }
                }
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** Existing {@code .hgtags} lines longer than the limit are discarded unread: a line of exactly the limit is read, one byte more is dropped (S14 M-7, D-10). */
    @Test
    void hgtagsLineMaxBytes_를_넘는_기존_줄은_버린다() throws Exception {
        Path work = SafeFiles.newTempDir("crl");
        try {
            for (int pad : new int[] {54, 55}) { // The deleting line is `<40 zeros> alpha` plus padding spaces: 46 + 54 = 100 (exactly the limit) or 101 (over it)
                try (Hg hg = newRepo(work.resolve("p" + pad), 100)) {
                    var base = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("base").setDate(WHEN)
                            .addChange(new FileChange.Put("a", text("a"), null)).call();
                    String hex = base.node().toHex();
                    String tags = hex + " alpha\n" + "0".repeat(40) + " alpha" + " ".repeat(pad) + "\n";
                    var withTags = hg.commit().setParent(new ParentSpec.Node(base.node())).setUser(USER).setMessage("tags")
                            .setDate(WHEN).addChange(new FileChange.Put(".hgtags", text(tags), null)).call();
                    var cmd = hg.tag().setParent(new ParentSpec.Node(withTags.node())).setNames(List.of("alpha"))
                            .setTarget(base.node()).setUser(USER).setDate(WHEN);
                    if (pad == 54) {
                        // The deleting line is read, so alpha no longer exists as a name
                        assertThat(cmd.call().node()).isNotEqualTo(NodeId.zero());
                    } else {
                        // The deleting line is dropped, so alpha still exists
                        assertThatThrownBy(cmd::call).isInstanceOfSatisfying(HgRejectedException.class,
                                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.TAGEXISTS));
                    }
                }
            }
            try (Hg hg = newRepo(work.resolve("dflt"), 1 << 20)) {
                var base = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("base").setDate(WHEN)
                        .addChange(new FileChange.Put("a", text("a"), null)).call();
                String tags = base.node().toHex() + " alpha\n" + "0".repeat(40) + " alpha" + " ".repeat(55) + "\n";
                var withTags = hg.commit().setParent(new ParentSpec.Node(base.node())).setUser(USER).setMessage("tags")
                        .setDate(WHEN).addChange(new FileChange.Put(".hgtags", text(tags), null)).call();
                assertThat(hg.tag().setParent(new ParentSpec.Node(withTags.node())).setNames(List.of("alpha"))
                        .setTarget(base.node()).setUser(USER).setDate(WHEN).call().node()).isNotEqualTo(NodeId.zero());
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** Creates a tag under {@code -Xmx256m} on top of a 256 MiB {@code .hgtags} that contains repeated lines for the same names and one 8 MiB line (M-7). */
    @Test
    @Tag("heavy")
    void 큰_hgtags_에서도_태그를_만든다() throws Exception {
        Path work = SafeFiles.newTempDir("crh");
        try (Hg hg = newRepo(work.resolve("r"))) {
            var base = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("base").setDate(WHEN)
                    .addChange(new FileChange.Put("a", text("a"), null)).call();
            String hex1 = base.node().toHex();
            long target = 256L << 20;
            FileContent big = () -> new InputStream() {
                long done;
                int pos;
                byte[] cur = new byte[0];
                int phase;

                @Override
                public int read() {
                    byte[] one = new byte[1];
                    return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
                }

                @Override
                public int read(byte[] b, int off, int len) {
                    if (done >= target) {
                        return -1;
                    }
                    if (pos >= cur.length) {
                        if (phase == 0 && done > (64L << 20)) {
                            phase = 1;
                            cur = (hex1 + " " + "x".repeat(8 << 20) + "\n").getBytes(StandardCharsets.ISO_8859_1);
                        } else {
                            cur = (hex1 + " alpha\n" + "0".repeat(40) + " alpha\n" + hex1 + " beta\n").getBytes(StandardCharsets.ISO_8859_1);
                        }
                        pos = 0;
                    }
                    int n = Math.min(len, cur.length - pos);
                    System.arraycopy(cur, pos, b, off, n);
                    pos += n;
                    done += n;
                    return n;
                }
            };
            var withTags = hg.commit().setParent(new ParentSpec.Node(base.node())).setUser(USER).setMessage("tags").setDate(WHEN)
                    .addChange(new FileChange.Put(".hgtags", big, null)).call();
            var tagged = hg.tag().setParent(new ParentSpec.Node(withTags.node())).setNames(List.of("gamma")).setTarget(base.node())
                    .setUser(USER).setDate(WHEN).call();
            assertThat(tagged.node()).isNotEqualTo(NodeId.zero());
            assertThat(tagged.changes()).hasSize(1);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static long storeSize(Path store) throws Exception {
        try (var s = Files.walk(store)) {
            return s.filter(Files::isRegularFile).mapToLong(p -> p.toFile().length()).sum();
        }
    }

    /** Deterministic pseudo-random content: the same arguments give the same bytes, and {@code tail} appends 7 extra bytes at the end. */
    private static FileContent generated(long size, boolean tail) {
        return () -> new InputStream() {
            long left = size + (tail ? 7 : 0);
            long i;

            @Override
            public int read() {
                byte[] one = new byte[1];
                return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (left <= 0) {
                    return -1;
                }
                int n = (int) Math.min(len, left);
                for (int k = 0; k < n; k++) {
                    long p = i + k;
                    b[off + k] = (byte) (p >= size ? 'x' : (p * 2654435761L >>> 13) & 0xff);
                }
                i += n;
                left -= n;
                return n;
            }
        };
    }
}
