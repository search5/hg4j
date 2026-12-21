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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.RepoPath;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S16 E-8, P-2: commits with file names that are not valid UTF-8 ({@code Put}, {@code Rename}, {@code Copy}, {@code Delete}) are stored and read back byte for byte. No reference vectors; the real hg checks the result. */
class NonUtf8PathCommitTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static Hg newRepo(Path dir) throws Exception {
        return Hg.init().setDirectory(dir).setOptions(OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build())).call();
    }

    private static RepoPath raw(int... b) {
        byte[] x = new byte[b.length];
        for (int i = 0; i < b.length; i++) {
            x[i] = (byte) b[i];
        }
        return RepoPath.ofBytes(x);
    }

    private static FileContent text(String s) {
        return FileContent.of(s.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void 바이트_경로의_쓰기와_이름_바꾸기_복사_삭제가_원본_hg_verify_를_통과한다() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("nu8");
        try (Hg hg = newRepo(work.resolve("r"))) {
            RepoPath ff = raw(0xff, 'a'); // starts with 0xff
            RepoPath bad = raw('d', 0xc3, 0x28, '/', 'x'); // an invalid UTF-8 sequence
            RepoPath lat = raw('l', 0xe9, '.', 't'); // latin-1 \u00e9, a different file from the UTF-8 \u00e9
            RepoPath utf = RepoPath.of("lé.t"); // UTF-8 \u00e9
            var one = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("one").setDate(WHEN)
                    .addChange(new FileChange.Put(ff, text("ff\n"), null)).addChange(new FileChange.Put(bad, text("bad\n"), null))
                    .addChange(new FileChange.Put(lat, text("latin\n"), null)).addChange(new FileChange.Put(utf, text("utf\n"), null)).call();
            RepoPath moved = raw(0x80, 0x81, '/', 'm');
            RepoPath copy = raw('c', 0xfe);
            var two = hg.commit().setParent(new ParentSpec.Node(one.node())).setUser(USER).setMessage("two").setDate(WHEN)
                    .addChange(new FileChange.Rename(ff, moved, null, null)).addChange(new FileChange.Copy(bad, copy, null, null))
                    .addChange(new FileChange.Delete(lat)).call();
            TestHg.Out v = TestHg.run(work.resolve("r"), "verify");
            assertThat(v.rc()).as(v.out()).isZero();
            assertThat(v.out()).contains("checked 2 changesets with 6 changes to 6 files");
            assertThat(TestHg.run(work.resolve("r"), "log", "-r", "1", "-T", "{join(files, '|')|hex}").out().trim())
                    .isEqualTo("63fe7c6ce92e747c80812f6d7cff61");
            // Reading back with byte paths
            assertThat(hg.cat().setRevision(two.node()).setPath(moved).call()).isEqualTo("ff\n".getBytes(StandardCharsets.UTF_8));
            assertThat(hg.cat().setRevision(two.node()).setPath(copy).call()).isEqualTo("bad\n".getBytes(StandardCharsets.UTF_8));
            assertThat(hg.cat().setRevision(one.node()).setPath(lat).call()).isEqualTo("latin\n".getBytes(StandardCharsets.UTF_8));
            assertThat(hg.cat().setRevision(one.node()).setPath(utf).call()).isEqualTo("utf\n".getBytes(StandardCharsets.UTF_8));
            // The copy records (the copy metadata of the rename) also keep the original bytes
            assertThat(TestHg.run(work.resolve("r"), "log", "-r", "1", "-T", "{file_copies % '{source|hex}>{name|hex}|'}").out().trim())
                    .contains(HexFormat.of().formatHex(new byte[] {(byte) 0xff, 'a'}) + ">")
                    .contains(HexFormat.of().formatHex(new byte[] {'d', (byte) 0xc3, '(', '/', 'x'}) + ">");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 바이트_경로도_줄바꿈과_NUL_과_dot_hg_는_거절한다() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("nu8");
        try (Hg hg = newRepo(work.resolve("r"))) {
            for (RepoPath p : new RepoPath[] {raw(0xff, '\n', 'a'), raw(0xff, '\r'), raw('a', 0, 0xff), raw(0xff, '/', '.', 'h', 'g', '/', 'x'),
                raw(0xff, '/', '/', 'a'), raw('/', 0xff)}) {
                assertThatThrownBy(() -> hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("m").setDate(WHEN)
                        .addChange(new FileChange.Put(p, text("x"), null)).call()).as(java.util.Arrays.toString(p.bytes()))
                        .isInstanceOfSatisfying(HgRejectedException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.PATH));
            }
            assertThat(TestHg.run(work.resolve("r"), "log", "-T", "{rev}\n").out()).isEmpty();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
    private static String files(Path repo, int rev) throws Exception {
        return TestHg.run(repo, "log", "-r", String.valueOf(rev), "-T", "{join(files, '|')|hex}").out().trim();
    }

    private static String manifest(Path repo, int rev) throws Exception {
        return TestHg.run(repo, "manifest", "-r", String.valueOf(rev), "--debug").out().replaceAll("[0-9a-f]{40} [0-9]{3} [* ] ", "").replace('\uFFFD', '?').trim();
    }

    /** S16 E-8: when the parent has no UTF-8 form of a string path but has the ISO-8859-1 form, the string path modifies that existing file and keeps its bytes. */
    @Test
    void 문자열_경로는_UTF_8_판이_없으면_있는_ISO_8859_1_파일을_고치고_바이트를_유지한다() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("nu8e8");
        try (Hg hg = newRepo(work.resolve("r"))) {
            RepoPath lat = raw('l', 0xe9, '.', 't');
            var one = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("one").setDate(WHEN)
                    .addChange(new FileChange.Put(lat, text("latin\n"), null)).call();
            // Modify: the string "l\u00e9.t" refers to the existing latin-1 file, not to a new UTF-8 file
            var two = hg.commit().setParent(new ParentSpec.Node(one.node())).setUser(USER).setMessage("two").setDate(WHEN)
                    .addChange(new FileChange.Put("l\u00e9.t", text("changed\n"), null)).call();
            assertThat(files(work.resolve("r"), 1)).isEqualTo("6ce92e74");
            assertThat(manifest(work.resolve("r"), 1)).isEqualTo("l?.t"); // the byte e9 is not UTF-8 (had it been the UTF-8 form of l\u00e9.t, the accented letter would show)
            assertThat(hg.cat().setRevision(two.node()).setPath(lat).call()).isEqualTo("changed\n".getBytes(StandardCharsets.UTF_8));
            // The source of a rename and a delete resolve the same way
            var three = hg.commit().setParent(new ParentSpec.Node(two.node())).setUser(USER).setMessage("three").setDate(WHEN)
                    .addChange(new FileChange.Rename("l\u00e9.t", "n.t", null, null)).call();
            assertThat(manifest(work.resolve("r"), 2)).isEqualTo("n.t");
            var four = hg.commit().setParent(new ParentSpec.Node(one.node())).setUser(USER).setMessage("four").setDate(WHEN)
                    .addChange(new FileChange.Delete("l\u00e9.t")).call();
            assertThat(manifest(work.resolve("r"), 3)).isEmpty();
            TestHg.Out v = TestHg.run(work.resolve("r"), "verify");
            assertThat(v.rc()).as(v.out()).isZero();
            assertThat(three.node()).isNotNull();
            assertThat(four.node()).isNotNull();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** E-8: when a UTF-8 form exists, a string path modifies it; a byte path always addresses exactly those bytes (either form). When neither exists, a new path is created as UTF-8. */
    @Test
    void 문자열_경로는_UTF_8_판이_있으면_그것을_고치고_아무것도_없으면_UTF_8_로_만든다() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("nu8e8b");
        try (Hg hg = newRepo(work.resolve("r"))) {
            RepoPath lat = raw('l', 0xe9, '.', 't');
            var one = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("one").setDate(WHEN)
                    .addChange(new FileChange.Put(lat, text("latin\n"), null)).addChange(new FileChange.Put(RepoPath.of("l\u00e9.t"), text("utf\n"), null))
                    .call();
            var two = hg.commit().setParent(new ParentSpec.Node(one.node())).setUser(USER).setMessage("two").setDate(WHEN)
                    .addChange(new FileChange.Put("l\u00e9.t", text("utf2\n"), null)).call();
            assertThat(hg.cat().setRevision(two.node()).setPath(RepoPath.of("l\u00e9.t")).call()).isEqualTo("utf2\n".getBytes(StandardCharsets.UTF_8));
            assertThat(hg.cat().setRevision(two.node()).setPath(lat).call()).isEqualTo("latin\n".getBytes(StandardCharsets.UTF_8));
            // A UTF-8 path addressed exactly by bytes creates a new UTF-8 file even when only the latin-1 form exists
            Path work2 = SafeFiles.newTempDir("nu8e8c");
            try (Hg hg2 = newRepo(work2.resolve("r"))) {
                var a = hg2.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("a").setDate(WHEN)
                        .addChange(new FileChange.Put(lat, text("latin\n"), null)).call();
                hg2.commit().setParent(new ParentSpec.Node(a.node())).setUser(USER).setMessage("b").setDate(WHEN)
                        .addChange(new FileChange.Put(RepoPath.ofBytes("l\u00e9.t".getBytes(StandardCharsets.UTF_8)), text("utf\n"), null)).call();
                assertThat(TestHg.run(work2.resolve("r"), "manifest", "-r", "1").out().lines().count()).isEqualTo(2);
            } finally {
                SafeFiles.deleteTree(work2);
            }
            // When neither form exists, the new path is UTF-8
            Path work3 = SafeFiles.newTempDir("nu8e8d");
            try (Hg hg3 = newRepo(work3.resolve("r"))) {
                hg3.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("a").setDate(WHEN)
                        .addChange(new FileChange.Put("l\u00e9.t", text("utf\n"), null)).call();
                assertThat(files(work3.resolve("r"), 0)).isEqualTo(HexFormat.of().formatHex("l\u00e9.t".getBytes(StandardCharsets.UTF_8)));
            } finally {
                SafeFiles.deleteTree(work3);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
    /** A string path is resolved against the parent only, so even when the same request also creates the UTF-8 form, the result does not depend on the order of the changes. */
    @Test
    void 같은_요청의_UTF_8_판_만들기는_순서와_무관하게_같은_결과다() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("nu8order");
        try (Hg hg = newRepo(work.resolve("r"))) {
            RepoPath lat = raw('l', 0xe9, '.', 't');
            var one = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("one").setDate(WHEN)
                    .addChange(new FileChange.Put(lat, text("latin\n"), null)).call();
            FileChange byString = new FileChange.Put("l\u00e9.t", text("changed\n"), null);
            FileChange newUtf8 = new FileChange.Put(RepoPath.ofBytes("l\u00e9.t".getBytes(StandardCharsets.UTF_8)), text("utf\n"), null);
            var first = hg.commit().setParent(new ParentSpec.Node(one.node())).setUser(USER).setMessage("two").setDate(WHEN)
                    .addChange(byString).addChange(newUtf8).call();
            var second = hg.commit().setParent(new ParentSpec.Node(one.node())).setUser(USER).setMessage("two").setDate(WHEN)
                    .addChange(newUtf8).addChange(byString).call();
            assertThat(second.node()).isEqualTo(first.node());
            assertThat(hg.cat().setRevision(first.node()).setPath(lat).call()).isEqualTo("changed\n".getBytes(StandardCharsets.UTF_8));
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** Modifying a largefile whose name is latin-1 through a string path modifies that file's standin. */
    @Test
    void 문자열_경로는_latin_1_이름의_largefile_standin_을_고친다() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("nu8large");
        try {
            assertThat(TestHg.run(work, "init", "r").rc()).isZero();
            Path dir = work.resolve("r");
            Files.writeString(dir.resolve(".hg/hgrc"), "[extensions]\nlargefiles =\n");
            // Java cannot create a file with a latin-1 byte name, so a shell creates it and hg adds it as a largefile
            Process p = new ProcessBuilder("bash", "-c", "ulimit -v 4000000; export HGRCPATH=/dev/null HGUSER=t; n=$(printf 'l\\351.big'); "
                    + "echo one > $n && /usr/bin/hg add -q --large $n && /usr/bin/hg commit -q -m one -d '0 0'").directory(dir.toFile())
                    .redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
            assertThat(p.waitFor()).as(out).isZero();
            try (Hg hg = Hg.open(dir, OpenOptions.defaults().environment(HgEnvironment.builder()
                    .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build()))) {
                hg.commit().setParent(new ParentSpec.Node(hg.tip().call())).setUser(USER).setMessage("two").setDate(WHEN)
                        .addChange(new FileChange.Put("l\u00e9.big", text("two\n"), null)).call();
            }
            String standin = HexFormat.of().formatHex(".hglf/l".getBytes(StandardCharsets.UTF_8)) + "e9"
                    + HexFormat.of().formatHex(".big".getBytes(StandardCharsets.UTF_8));
            assertThat(files(dir, 0)).isEqualTo(standin);
            assertThat(files(dir, 1)).isEqualTo(standin);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** S16 E-4: in the legacy layout without a store ({@code usestore=false}) file names are the file-system names themselves, so a byte name that Java cannot create is rejected instead of creating a differently named file, and the repository stays unchanged. */
    @Test
    void store_가_없는_옛_배치는_UTF_8_아닌_이름을_거절하고_저장소는_그대로다() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("nu8old");
        try {
            TestHg.Out o = TestHg.run(work, "init", "--config", "format.usestore=false", "--config", "format.dotencode=false",
                    "--config", "format.usefncache=false", "--config", "format.generaldelta=false", "r");
            assertThat(o.rc()).as(o.out()).isZero();
            Path repo = work.resolve("r");
            try (Hg hg = Hg.open(repo, OpenOptions.defaults().environment(HgEnvironment.builder()
                    .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build()))) {
                var base = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("one").setDate(WHEN)
                        .addChange(new FileChange.Put("a.txt", text("a\n"), null)).call();
                java.util.List<Path> before;
                try (var walk = java.nio.file.Files.walk(repo.resolve(".hg"))) {
                    before = walk.sorted().toList();
                }
                assertThatThrownBy(() -> hg.commit().setParent(new ParentSpec.Node(base.node())).setUser(USER).setMessage("two").setDate(WHEN)
                        .addChange(new FileChange.Put(raw(0xff, 'a'), text("x\n"), null)).call())
                        .isInstanceOf(io.github.search5.hg4j.errors.HgException.class)
                        .satisfies(e -> assertThat(String.valueOf(e.getMessage())).doesNotContain("\uFFFD"));
                try (var walk = java.nio.file.Files.walk(repo.resolve(".hg"))) {
                    assertThat(walk.sorted().toList()).as("부분 쓰기와 다른 이름의 파일이 없다").isEqualTo(before);
                }
            }
            TestHg.Out v = TestHg.run(repo, "verify", "-q");
            assertThat(v.rc()).as(v.out()).isZero();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
