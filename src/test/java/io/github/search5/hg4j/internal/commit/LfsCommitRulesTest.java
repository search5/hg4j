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
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.FileMode;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S14 9.1 and 9.2 rules that have no reference vectors: adding the {@code lfs} requirement (C-42), object location in a legacy layout
 * without a store, pointer text supplied as file content (C-43), repositories with missing objects (C-48), the size threshold,
 * pointers carrying copy information, and repositories without the largefiles requirement. The repositories produced are read back
 * by the real hg ({@code verify} and {@code cat}) as a black box; the tests are skipped without hg.
 */
class LfsCommitRulesTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static Path newRepo(Path work, String hgrc, boolean legacy) throws Exception {
        Path dir = work.resolve("r");
        if (legacy) {
            TestHg.Out o = TestHg.run(work, "init", "--config", "format.usestore=false", "--config", "format.dotencode=false",
                    "--config", "format.usefncache=false", "--config", "format.generaldelta=false", "r");
            assertThat(o.rc()).as(o.out()).isZero();
        } else {
            Hg.init().setDirectory(dir).setOptions(options()).call().close();
        }
        Files.writeString(dir.resolve(".hg/hgrc"), hgrc, StandardCharsets.UTF_8);
        return dir;
    }

    private static String commit(Path dir, String parent, FileChange... changes) throws Exception {
        try (Hg hg = Hg.open(dir, options())) {
            var c = hg.commit().setParent(parent == null ? new ParentSpec.Root() : new ParentSpec.Node(NodeId.fromHex(parent)))
                    .setUser(USER).setMessage("m").setDate(WHEN);
            for (FileChange f : changes) {
                c.addChange(f);
            }
            return c.call().node().toHex();
        }
    }

    private static FileChange put(String path, String content) {
        return new FileChange.Put(path, FileContent.of(content.getBytes(StandardCharsets.ISO_8859_1)), null);
    }

    private static String sha256(String s) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.ISO_8859_1)));
    }

    private static Path object(Path dir, String store, String oid) {
        return dir.resolve(".hg").resolve(store).resolve("lfs/objects").resolve(oid.substring(0, 2)).resolve(oid.substring(2));
    }

    private static String requires(Path dir) throws IOException {
        Path p = Files.exists(dir.resolve(".hg/store/requires")) ? dir.resolve(".hg/store/requires") : dir.resolve(".hg/requires");
        return Files.readString(p);
    }

    private static void verifyClean(Path dir) throws Exception {
        TestHg.Out v = TestHg.run(dir, "verify", "-q");
        assertThat(v.rc()).as(v.out()).isZero();
    }

    private static final String LFS_BIN = "[extensions]\nlfs =\n[lfs]\ntrack = **.bin\n";

    @Test
    void 요구_lfs_는_첫_LFS_개정에서_더하고_그_전에는_더하지_않는다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("lfsc");
        try {
            Path dir = newRepo(work, LFS_BIN, false);
            String plain = commit(dir, null, put("a.txt", "plain\n"));
            assertThat(requires(dir)).doesNotContain("lfs");
            String n = commit(dir, plain, put("b.bin", "binary content\n"));
            assertThat(requires(dir)).contains("lfs\n").contains("store");
            assertThat(Files.isRegularFile(object(dir, "store", sha256("binary content\n")))).isTrue();
            verifyClean(dir);
            assertThat(TestHg.run(dir, "cat", "-r", n, "b.bin").out()).isEqualTo("binary content\n");
            // The stored text is the pointer, and the revision carries the external-storage flag 0x2000
            Revlog fl = Revlog.open(dir.resolve(".hg/store/data/b.bin.i"), dir.resolve(".hg/store/data/b.bin.d"));
            assertThat(fl.flags(0) & Revlog.FLAG_EXTSTORED).isNotZero();
            assertThat(new String(fl.rawText(0), StandardCharsets.ISO_8859_1)).isEqualTo("version https://git-lfs.github.com/spec/v1\noid sha256:"
                    + sha256("binary content\n") + "\nsize 15\nx-is-binary 0\n");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void store_가_없는_옛_배치는_객체를_dot_hg_lfs_에_두고_requires_의_기존_줄을_모두_보존한다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("lfsc");
        try {
            Path dir = newRepo(work, LFS_BIN, true);
            String before = Files.readString(dir.resolve(".hg/requires"));
            assertThat(before).doesNotContain("store");
            String n = commit(dir, null, put("a.bin", "legacy\n"));
            assertThat(Files.isRegularFile(object(dir, "", sha256("legacy\n")))).isTrue();
            List<String> lines = Files.readAllLines(dir.resolve(".hg/requires"));
            assertThat(lines).containsAll(before.lines().toList()).contains("lfs");
            assertThat(TestHg.run(dir, "cat", "-r", n, "a.bin").out()).isEqualTo("legacy\n");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 포인터_글을_내용으로_주어도_포인터로_해석하지_않는다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("lfsc");
        try {
            Path dir = newRepo(work, LFS_BIN, false);
            String pointer = "version https://git-lfs.github.com/spec/v1\noid sha256:" + "ab".repeat(32) + "\nsize 5\n";
            String plain = commit(dir, null, put("p.txt", pointer));
            assertThat(TestHg.run(dir, "cat", "-r", plain, "p.txt").out()).isEqualTo(pointer);
            Revlog pl = Revlog.open(dir.resolve(".hg/store/data/p.txt.i"), dir.resolve(".hg/store/data/p.txt.d"));
            assertThat(pl.flags(0)).isZero();
            // When the path is tracked, the pointer-looking text itself becomes the object's content
            String n = commit(dir, plain, put("q.bin", pointer));
            assertThat(Files.readString(object(dir, "store", sha256(pointer)), StandardCharsets.ISO_8859_1)).isEqualTo(pointer);
            assertThat(TestHg.run(dir, "cat", "-r", n, "q.bin").out()).isEqualTo(pointer);
            verifyClean(dir);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void lfs_threshold_는_크기가_넘을_때만_LFS_이다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("lfsc");
        try {
            Path dir = newRepo(work, "[extensions]\nlfs =\n[lfs]\nthreshold = 10\n", false);
            commit(dir, null, put("ten", "0123456789"), put("eleven", "0123456789A"));
            assertThat(Files.isRegularFile(object(dir, "store", sha256("0123456789A")))).isTrue();
            assertThat(Files.isRegularFile(object(dir, "store", sha256("0123456789")))).isFalse();
            verifyClean(dir);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 복사_정보는_포인터에_들어가고_실제_hg_가_복사로_읽는다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("lfsc");
        try {
            Path dir = newRepo(work, LFS_BIN, false);
            String first = commit(dir, null, put("a.bin", "source\n"));
            String n;
            try (Hg hg = Hg.open(dir, options())) {
                n = hg.commit().setParent(new ParentSpec.Node(NodeId.fromHex(first))).setUser(USER).setMessage("cp").setDate(WHEN)
                        .addChange(new FileChange.Copy("a.bin", "b.bin", FileContent.of("changed\n".getBytes(StandardCharsets.ISO_8859_1)), null))
                        .call().node().toHex();
            }
            Revlog fl = Revlog.open(dir.resolve(".hg/store/data/b.bin.i"), dir.resolve(".hg/store/data/b.bin.d"));
            String ptr = new String(fl.rawText(0), StandardCharsets.ISO_8859_1);
            assertThat(ptr).contains("x-hg-copy a.bin\n").contains("x-hg-copyrev ");
            TestHg.Out log = TestHg.run(dir, "log", "-r", n, "-T", "{file_copies}");
            assertThat(log.out()).isEqualTo("b.bin (a.bin)");
            assertThat(TestHg.run(dir, "cat", "-r", n, "b.bin").out()).isEqualTo("changed\n");
            verifyClean(dir);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void LFS_개정_뒤의_보통_개정은_포인터를_바탕으로_delta_하지_않고_실제_hg_가_읽는다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("lfsc");
        try {
            Path dir = newRepo(work, LFS_BIN, false);
            String body = "line\n".repeat(400);
            String a = commit(dir, null, put("a.bin", body));
            // With tracking switched off, the next revision of the same path is stored as plain text (whether the parent was LFS is not considered)
            Files.writeString(dir.resolve(".hg/hgrc"), "[extensions]\nlfs =\n");
            String b = commit(dir, a, put("a.bin", body + "one more\n"));
            Files.writeString(dir.resolve(".hg/hgrc"), LFS_BIN);
            String c = commit(dir, b, put("a.bin", body + "one more\ntwo more\n"));
            Revlog fl = Revlog.open(dir.resolve(".hg/store/data/a.bin.i"), dir.resolve(".hg/store/data/a.bin.d"));
            assertThat(fl.flags(0) & Revlog.FLAG_EXTSTORED).isNotZero();
            assertThat(fl.flags(1)).isZero();
            assertThat(fl.deltaParent(1)).as("포인터 글을 바탕으로 한 delta 가 아니다").isLessThan(0);
            assertThat(fl.flags(2) & Revlog.FLAG_EXTSTORED).isNotZero();
            assertThat(TestHg.run(dir, "cat", "-r", a, "a.bin").out()).isEqualTo(body);
            assertThat(TestHg.run(dir, "cat", "-r", b, "a.bin").out()).isEqualTo(body + "one more\n");
            assertThat(TestHg.run(dir, "cat", "-r", c, "a.bin").out()).isEqualTo(body + "one more\ntwo more\n");
            verifyClean(dir);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void symlink_도_LFS_가_될_수_있다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("lfsc");
        try {
            Path dir = newRepo(work, "[extensions]\nlfs =\n[lfs]\ntrack = **.lnk\n", false);
            String n = commit(dir, null, new FileChange.Put("t.lnk", FileContent.of("target/x".getBytes(StandardCharsets.ISO_8859_1)), FileMode.SYMLINK));
            assertThat(Files.isRegularFile(object(dir, "store", sha256("target/x")))).isTrue();
            assertThat(TestHg.run(dir, "manifest", "-r", n, "--debug").out()).contains("644 @ t.lnk").doesNotContain("755");
            verifyClean(dir);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 객체가_빠진_저장소는_놓기와_지우기는_되고_내용을_읽어야_하는_일은_lfsmissing_이다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("lfsc");
        try {
            Path dir = newRepo(work, LFS_BIN, false);
            String first = commit(dir, null, put("a.bin", "alpha\n"), put("keep.txt", "k\n"));
            Files.delete(object(dir, "store", sha256("alpha\n")));
            // Placing a new object works without the parent's object
            String second = commit(dir, first, put("a.bin", "beta\n"));
            assertThat(Files.isRegularFile(object(dir, "store", sha256("beta\n")))).isTrue();
            // The same content (same pointer oid and size) means nothing changed, and the commit is rejected as NOCHANGE
            Files.delete(object(dir, "store", sha256("beta\n")));
            assertThatThrownBy(() -> commit(dir, second, put("a.bin", "beta\n"))).isInstanceOfSatisfying(
                    io.github.search5.hg4j.errors.HgRejectedException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.NOCHANGE));
            // Deleting works without the object
            String third = commit(dir, second, new FileChange.Delete("a.bin"));
            assertThat(third).isNotEmpty();
            // A rename that supplies no content needs to read the object, so it is rejected and the repository stays unchanged
            String snap = snapshot(dir);
            assertThatThrownBy(() -> commit(dir, second, new FileChange.Rename("a.bin", "c.bin", null, null)))
                    .isInstanceOfSatisfying(HgLookupException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.LFS_MISSING));
            assertThat(snapshot(dir)).isEqualTo(snap);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 사용자_캐시를_켜도_커밋은_캐시를_보지_않는다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("lfsc");
        try {
            Path cache = work.resolve("cache");
            Path dir = newRepo(work, LFS_BIN + "[lfs]\nusercache = " + cache + "\n[experimental]\nlfs.disableusercache = false\n", false);
            String first = commit(dir, null, put("a.bin", "alpha\n"));
            Path obj = object(dir, "store", sha256("alpha\n"));
            Path cached = cache.resolve(sha256("alpha\n").substring(0, 2)).resolve(sha256("alpha\n").substring(2));
            Files.createDirectories(cached.getParent());
            Files.move(obj, cached);
            assertThatThrownBy(() -> commit(dir, first, new FileChange.Rename("a.bin", "c.bin", null, null)))
                    .isInstanceOfSatisfying(HgLookupException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.LFS_MISSING));
            assertThat(Files.exists(obj)).isFalse();
            assertThat(Files.isRegularFile(cached)).isTrue();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void largefiles_요구가_없으면_패턴과_크기를_보지_않는다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("lfsc");
        try {
            Path dir = newRepo(work, "[extensions]\nlargefiles =\n[largefiles]\npatterns = *.big\nminsize = 1\n", false);
            String n = commit(dir, null, put("x.big", "BIG\n"));
            assertThat(TestHg.run(dir, "manifest", "-r", n).out()).isEqualTo("x.big\n");
            assertThat(requires(dir)).doesNotContain("largefiles");
            assertThat(dir.resolve(".hg/largefiles")).doesNotExist();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 틀린_largefiles_minsize_로_더하면_명세의_글로_거절하고_저장소는_그대로다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path copy = vectors.Vectors.bundle("S14", "repos.tar.xz").freshCopy("large");
        try {
            Path dir = copy.resolve("large");
            Files.writeString(dir.resolve(".hg/hgrc"), "[extensions]\nlargefiles =\n[largefiles]\nminsize = abc\n");
            String tip = TestHg.run(dir, "log", "-r", "tip", "-T", "{node}").out();
            String before = snapshot(dir);
            try (Hg hg = Hg.open(dir, options())) {
                assertThatThrownBy(() -> hg.commit().setParent(new ParentSpec.Node(NodeId.fromHex(tip))).setUser(USER).setMessage("x")
                        .setDate(WHEN).addChange(put("new.txt", "n\n")).call())
                        .hasMessageContaining("largefiles: size must be number (not abc)");
            }
            assertThat(snapshot(dir)).isEqualTo(before);
        } finally {
            SafeFiles.deleteTree(copy);
        }
    }

    @Test
    void largefile_복사는_standin_을_복사하고_객체를_늘리지_않는다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path copy = vectors.Vectors.bundle("S14", "repos.tar.xz").freshCopy("large");
        try {
            Path dir = copy.resolve("large");
            Files.writeString(dir.resolve(".hg/hgrc"), "[extensions]\nlargefiles =\n[largefiles]\npatterns = *.big\nminsize = 1\n");
            String tip = TestHg.run(dir, "log", "-r", "tip", "-T", "{node}").out();
            String n;
            try (Hg hg = Hg.open(dir, options())) {
                n = hg.commit().setParent(new ParentSpec.Node(NodeId.fromHex(tip))).setUser(USER).setMessage("cp").setDate(WHEN)
                        .addChange(new FileChange.Copy("big", "dup", null, null)).call().node().toHex();
            }
            assertThat(TestHg.run(dir, "log", "-r", n, "-T", "{files}").out()).isEqualTo(".hglf/dup");
            assertThat(TestHg.run(dir, "log", "-r", n, "-T", "{file_copies}").out()).isEqualTo(".hglf/dup (.hglf/big)");
            assertThat(TestHg.run(dir, "cat", "-r", n, ".hglf/dup").out()).isEqualTo(TestHg.run(dir, "cat", "-r", n, ".hglf/big").out());
            try (Stream<Path> s = Files.list(dir.resolve(".hg/largefiles"))) {
                assertThat(s.filter(p -> p.getFileName().toString().matches("[0-9a-f]{40}")).count()).isEqualTo(1);
            }
            verifyClean(dir);
        } finally {
            SafeFiles.deleteTree(copy);
        }
    }

    /** Lists names and sizes of the repository files, excluding LFS object directories, locks and undo files; used to check that a rejected commit left the repository unchanged. */
    private static String snapshot(Path dir) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (Stream<Path> s = Files.walk(dir.resolve(".hg"))) {
            for (Path p : (Iterable<Path>) s.sorted()::iterator) {
                String rel = dir.relativize(p).toString();
                if (Files.isRegularFile(p) && !rel.contains("/lfs/") && !rel.endsWith("lock") && !rel.contains("undo")) {
                    sb.append(rel).append(' ').append(Files.size(p)).append('\n');
                }
            }
        }
        return sb.toString();
    }
}
