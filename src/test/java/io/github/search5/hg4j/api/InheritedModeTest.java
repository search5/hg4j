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
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import vectors.SafeFiles;

/**
 * S02 A-36: the permissions of new files and directories follow those of the {@code .hg/store} directory (a new file gets the value without execute bits, a new
 * directory gets it unchanged, and setgid is inherited the same way; the umask is ignored). Existing files are not changed, even when replaced wholesale. The same scenes are run with real hg 7.2 and compared.
 */
class InheritedModeTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static int mode(Path p) throws IOException {
        return (Integer) Files.getAttribute(p, "unix:mode", java.nio.file.LinkOption.NOFOLLOW_LINKS) & 07777;
    }

    private static void chmod(Path p, int m) throws IOException {
        Files.setAttribute(p, "unix:mode", m);
    }

    /** Permissions of the entries this scene created (repository-relative path to an octal string). */
    private static Map<String, String> modes(Path repo) throws IOException {
        Map<String, String> m = new TreeMap<>();
        String[] names = {"store/00changelog.i", "store/00changelog.d", "store/00manifest.i", "store/data/sub", "store/data/sub/dir",
            "store/data/sub/dir/a.txt.i", "store/fncache", "store/undo", "store/undo.backupfiles", "undo.desc", "bookmarks"};
        for (String n : names) {
            Path p = repo.resolve(".hg").resolve(n);
            if (Files.exists(p)) {
                m.put(n, Integer.toOctalString(mode(p)));
            }
        }
        return m;
    }

    private static Map<String, String> ours(Path repo, int storeMode) throws Exception {
        Path hgDir = repo.resolve(".hg");
        chmod(hgDir.resolve("store"), storeMode);
        try (Hg hg = Hg.open(repo, options())) {
            NodeId n = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("x").setDate(WHEN)
                    .addChange(new FileChange.Put("sub/dir/a.txt", FileContent.of("a\n".getBytes(StandardCharsets.UTF_8)), null))
                    .call().node();
            hg.bookmark().setName("foo").setTarget(n).call();
            return modes(repo);
        }
    }


    @ParameterizedTest
    @ValueSource(ints = {02770, 0750, 0700, 0777, 01770})
    void newFilesAndDirectoriesFollowTheStoreDirectoryMode(int storeMode) throws Exception {
        Path root = SafeFiles.newTempDir("imode");
        try {
            Path repo = root.resolve("r");
            Hg.init().setDirectory(repo).setOptions(options()).call().close();
            Map<String, String> got = ours(repo, storeMode);
            String file = Integer.toOctalString(storeMode & 0666);
            String dir = Integer.toOctalString(storeMode);
            assertThat(got.get("store/00changelog.i")).as("changelog index").isEqualTo(file);
            assertThat(got.get("store/00manifest.i")).isEqualTo(file);
            assertThat(got.get("store/data/sub")).as("새 폴더").isEqualTo(dir);
            assertThat(got.get("store/data/sub/dir")).isEqualTo(dir);
            assertThat(got.get("store/data/sub/dir/a.txt.i")).isEqualTo(file);
            assertThat(got.get("store/fncache")).isEqualTo(file);
            assertThat(got.get("store/undo")).isEqualTo(file);
            assertThat(got.get("undo.desc")).as("undo.desc").isEqualTo(file);
            assertThat(got.get("bookmarks")).as("bookmarks").isEqualTo(file);
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {02770, 0750, 0777})
    void sameAsRealHgForTheSameScene(int storeMode) throws Exception {
        assumeThat(TestHg.available()).isTrue();
        Path root = SafeFiles.newTempDir("imodehg");
        try {
            Path a = root.resolve("a");
            Hg.init().setDirectory(a).setOptions(options()).call().close();
            Map<String, String> got = ours(a, storeMode);
            Path b = root.resolve("b");
            assertThat(TestHg.run(root, "init", "b").rc()).isZero();
            chmod(b.resolve(".hg/store"), storeMode);
            Files.createDirectories(b.resolve("sub/dir"));
            Files.writeString(b.resolve("sub/dir/a.txt"), "a\n");
            assertThat(TestHg.run(b, "add", "-q").rc()).isZero();
            assertThat(TestHg.run(b, "commit", "-q", "-m", "x").rc()).isZero();
            assertThat(TestHg.run(b, "bookmark", "foo").rc()).isZero();
            Map<String, String> want = modes(b);
            for (var e : got.entrySet()) {
                if (want.containsKey(e.getKey())) {
                    assertThat(e.getValue()).as(e.getKey()).isEqualTo(want.get(e.getKey()));
                }
            }
            assertThat(want.keySet()).as("hg 가 만든 항목").containsAll(got.keySet());
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0750})
    void existingFilesKeepTheirModeWhenReplacedOrAppended(int storeMode) throws Exception {
        Path root = SafeFiles.newTempDir("imodekeep");
        try {
            Path repo = root.resolve("r");
            Hg.init().setDirectory(repo).setOptions(options()).call().close();
            chmod(repo.resolve(".hg/store"), storeMode);
            try (Hg hg = Hg.open(repo, options())) {
                NodeId n = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("x").setDate(WHEN)
                        .addChange(new FileChange.Put("a.txt", FileContent.of("a\n".getBytes(StandardCharsets.UTF_8)), null))
                        .call().node();
                hg.bookmark().setName("foo").setTarget(n).call();
                Path bm = repo.resolve(".hg/bookmarks");
                Path idx = repo.resolve(".hg/store/00changelog.i");
                chmod(bm, 0600);
                chmod(idx, 0600);
                hg.bookmark().setName("bar").setTarget(n).call();
                hg.commit().setParent(new ParentSpec.Node(n)).setUser(USER).setMessage("y").setDate(WHEN)
                        .addChange(new FileChange.Put("b.txt", FileContent.of("b\n".getBytes(StandardCharsets.UTF_8)), null)).call();
                assertThat(mode(bm)).as("바꿔 쓴 bookmarks 는 있던 권한을 유지").isEqualTo(0600);
                assertThat(mode(idx)).as("덧붙인 changelog 는 있던 권한을 유지").isEqualTo(0600);
            }
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    /** When the parent directory is setgid, directories of a new repository inherit setgid (by the kernel), and file permissions match real hg (A-36, S14 init). */
    @org.junit.jupiter.api.Test
    void initInsideSetgidParentMatchesRealHg() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        Path root = SafeFiles.newTempDir("imodeinit");
        try {
            Path parent = root.resolve("p");
            Files.createDirectories(parent);
            chmod(parent, 02775);
            Hg.init().setDirectory(parent.resolve("a")).setOptions(options()).call().close();
            assertThat(TestHg.run(parent, "init", "b").rc()).isZero();
            for (String n : new String[] {"", ".hg", ".hg/store", ".hg/requires", ".hg/store/requires", ".hg/cache"}) {
                Path a = parent.resolve("a").resolve(n);
                Path b = parent.resolve("b").resolve(n);
                if (Files.exists(b) && Files.exists(a)) {
                    assertThat(Integer.toOctalString(mode(a))).as("init %s".formatted(n)).isEqualTo(Integer.toOctalString(mode(b)));
                }
            }
        } finally {
            SafeFiles.deleteTree(root);
        }
    }
}
