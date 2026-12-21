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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.repo.RepositoryFormat;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S15 {@code init} rules that have no reference vectors (I-9, I-10, I-14, I-15): concurrent init, cleanup after failure, half-built {@code .hg} directories, relocatable repositories, and hg readability of every format choice. */
class InitRulesTest {
    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    @Test
    void 같은_폴더에_동시에_init_하면_하나만_성공한다() throws Exception {
        Path work = SafeFiles.newTempDir("ir");
        try {
            Path dest = work.resolve("same");
            int n = 8;
            ExecutorService pool = Executors.newFixedThreadPool(n);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Boolean>> fs = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                fs.add(pool.submit(() -> {
                    go.await();
                    try {
                        Hg.init().setDirectory(dest).setOptions(options()).call().close();
                        return true;
                    } catch (HgRepositoryException e) {
                        assertThat(e.kind()).isEqualTo(HgErrorKind.ALREADY_EXISTS);
                        return false;
                    }
                }));
            }
            go.countDown();
            int ok = 0;
            for (Future<Boolean> f : fs) {
                ok += f.get() ? 1 : 0;
            }
            pool.shutdownNow();
            assertThat(ok).isEqualTo(1);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 쓸_수_없는_부모에서_실패하면_이번에_만든_것만_지우고_오류에_경로가_없다() throws Exception {
        Path work = SafeFiles.newTempDir("ir");
        Path locked = work.resolve("locked");
        try {
            Files.createDirectories(locked);
            Files.writeString(work.resolve("keep.txt"), "keep");
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("r-xr-xr-x"));
            assertThatThrownBy(() -> Hg.init().setDirectory(locked.resolve("sub/repo")).setOptions(options()).call())
                    .isInstanceOfSatisfying(HgRepositoryException.class, e -> {
                        assertThat(e.kind()).isEqualTo(HgErrorKind.IO);
                        assertThat(e.getMessage()).doesNotContain(work.toString());
                    });
            try (var s = Files.list(locked)) {
                assertThat(s.count()).isZero();
            }
            assertThat(Files.readString(work.resolve("keep.txt"))).isEqualTo("keep");
        } finally {
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwxr-xr-x"));
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 빈_dot_hg_와_requires_없는_dot_hg_는_열지_않고_init_은_ALREADY_EXISTS() throws Exception {
        Path work = SafeFiles.newTempDir("ir");
        try {
            Path a = work.resolve("a");
            Files.createDirectories(a.resolve(".hg/store"));
            Files.createDirectories(a.resolve(".hg/cache"));
            assertThatThrownBy(() -> Hg.open(a, options())).isInstanceOf(HgRepositoryException.class);
            assertThat(Hg.inspect(a, options().environment()).status()).isEqualTo(io.github.search5.hg4j.model.RepositoryInfo.Status.EMPTY_OR_PARTIAL);
            assertThatThrownBy(() -> Hg.init().setDirectory(a).setOptions(options()).call())
                    .isInstanceOfSatisfying(HgRepositoryException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.ALREADY_EXISTS));
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 닫은_저장소를_폴더째_옮겨도_열리고_검사와_쓰기가_되며_옛_경로가_남지_않는다() throws Exception {
        Path work = SafeFiles.newTempDir("ir");
        try {
            RepositoryFormat[] formats = {RepositoryFormat.builder().build(), RepositoryFormat.builder().useStore(false).useFncache(false)
                    .dotencode(false).shareSafe(false).build(), RepositoryFormat.builder().useFncache(false).dotencode(false).build()};
            int i = 0;
            for (RepositoryFormat f : formats) {
                Path from = work.resolve("old" + i + "/repo");
                try (Hg hg = Hg.init().setDirectory(from).setFormat(f).setOptions(options()).call()) {
                    hg.configure().setValue("lfs", "track", "size(>1MB)").call();
                }
                Path to = work.resolve("new" + i + "/deeper/moved");
                Files.createDirectories(to.getParent());
                Files.move(from, to);
                try (Hg hg = Hg.open(to, options())) {
                    assertThat(hg.verify().call().ok()).isTrue();
                    hg.commit().setParent(new ParentSpec.Root()).setUser(new HgUser("t <t@e>")).setMessage("m")
                            .setDate(OffsetDateTime.of(2023, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC))
                            .addChange(new FileChange.Put("a/b.txt", FileContent.of("x".getBytes(StandardCharsets.UTF_8)), null)).call();
                    assertThat(hg.verify().call().changesets()).isEqualTo(1);
                }
                assertNoOldPath(to.resolve(".hg"), work.resolve("old" + i).toString());
                i++;
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** For each format choice of {@code init}, commits twice and has the real hg read the result with {@code verify} and {@code log}, which must report the same node (black box). Skipped without hg. */
    @Test
    void 형식마다_커밋한_저장소를_실제_hg_가_읽는다() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(io.github.search5.hg4j.internal.TestHg.available());
        Path work = SafeFiles.newTempDir("ir");
        try {
            List<RepositoryFormat> formats = List.of(RepositoryFormat.builder().build(),
                    RepositoryFormat.builder().useStore(false).useFncache(false).dotencode(false).shareSafe(false).build(),
                    RepositoryFormat.builder().useFncache(false).dotencode(false).build(),
                    RepositoryFormat.builder().revlogCompression(io.github.search5.hg4j.repo.RevlogCompression.ZLIB).generaldelta(false)
                            .sparseRevlog(false).build(),
                    RepositoryFormat.builder().nodemap(io.github.search5.hg4j.repo.NodemapMode.PERSISTENT).build(),
                    RepositoryFormat.builder().shareSafe(false).bookmarksInStore(true).build(),
                    RepositoryFormat.builder().deltaInfoFlags(true).internalPhase(true).dirstateTrackedHint(true).build());
            int i = 0;
            for (RepositoryFormat f : formats) {
                Path dir = work.resolve("f" + i++);
                String node;
                try (Hg hg = Hg.init().setDirectory(dir).setFormat(f).setOptions(options()).call()) {
                    var first = hg.commit().setParent(new ParentSpec.Root()).setUser(new HgUser("t <t@e>")).setMessage("one")
                            .setDate(OffsetDateTime.of(2023, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC))
                            .setBookmark("main", new io.github.search5.hg4j.write.BookmarkExpectation.Absent())
                            .addChange(new FileChange.Put("a/b.txt", FileContent.of("x\n".getBytes(StandardCharsets.UTF_8)), null)).call();
                    var second = hg.commit().setParent(new ParentSpec.Bookmark("main"))
                            .setBookmark("main", new io.github.search5.hg4j.write.BookmarkExpectation.At(first.node()))
                            .setUser(new HgUser("t <t@e>")).setMessage("two")
                            .setDate(OffsetDateTime.of(2023, 1, 2, 0, 0, 0, 0, ZoneOffset.UTC))
                            .addChange(new FileChange.Put("a/b.txt", FileContent.of("y\n".getBytes(StandardCharsets.UTF_8)), null)).call();
                    node = second.node().toHex();
                    assertThat(hg.verify().call().ok()).as("format " + (i - 1)).isTrue();
                }
                var v = io.github.search5.hg4j.internal.TestHg.run(dir, "--config", "storage.revlog.persistent-nodemap.slow-path=allow",
                        "--config", "storage.dirstate-v2.slow-path=allow", "verify", "-q");
                assertThat(v.rc()).as("format " + (i - 1) + " " + v.out()).isZero();
                var log = io.github.search5.hg4j.internal.TestHg.run(dir, "--config", "storage.revlog.persistent-nodemap.slow-path=allow",
                        "log", "-r", "main", "-T", "{node}");
                assertThat(log.out()).as("format " + (i - 1)).isEqualTo(node);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static void assertNoOldPath(Path hg, String old) throws IOException {
        try (var s = Files.walk(hg)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                if (Files.isRegularFile(p) && !Files.isSymbolicLink(p)) {
                    String content = new String(Files.readAllBytes(p), StandardCharsets.ISO_8859_1);
                    assertThat(content).as(p.toString()).doesNotContain(old);
                }
            }
        }
    }
}
