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
package io.github.search5.hg4j.internal.write;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * With the old no-store layout on a case-insensitive file system, rejects writes (commit, unbundle, pull) that would make two different names
 * one filelog, and leaves the repository unchanged. No such file system exists in this environment, so it is imitated with {@code A.i} as a symlink
 * pointing to {@code a.i}.
 */
class FlatNameFoldTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);
    private static final String[] FLAT = {"--config", "format.usestore=false", "--config", "format.use-persistent-nodemap=false",
        "--config", "format.use-share-safe=false"};

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .addressPolicy(io.github.search5.hg4j.transport.AddressPolicy.builder().allowLocalSources(true).build())
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static void hg(Path dir, String... args) throws Exception {
        TestHg.Out o = TestHg.run(dir, args);
        assertThat(o.rc()).as(o.out()).isZero();
    }

    private static void initFlat(Path work, String name) throws Exception {
        List<String> a = new ArrayList<>(List.of("init", name));
        a.addAll(List.of(FLAT));
        hg(work, a.toArray(String[]::new));
    }

    /** An old-layout repository {@code dst} holding {@code a}, and the bundle of {@code src}, which adds {@code A} on top of it. */
    private static Path scene(Path work) throws Exception {
        initFlat(work, "dst");
        Path dst = work.resolve("dst");
        Files.writeString(dst.resolve("a"), "lower\n");
        hg(dst, "ci", "-qAm", "a", "-d", "0 0");
        hg(work, "clone", "-q", "dst", "src");
        Path src = work.resolve("src");
        Files.writeString(src.resolve("A"), "upper\n");
        hg(src, "ci", "-qAm", "A", "-d", "0 0");
        hg(src, "bundle", "-q", "--base", "0", work.resolve("b.hg").toString());
        Files.createSymbolicLink(dst.resolve(".hg/data/A.i"), Path.of("a.i"));
        return dst;
    }

    private static Map<String, String> store(Path repo) throws Exception {
        Map<String, String> out = new TreeMap<>();
        Path hg = repo.resolve(".hg");
        try (Stream<Path> s = Files.walk(hg)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                String rel = hg.relativize(p).toString();
                if (rel.startsWith("data") || rel.startsWith("00")) {
                    out.put(rel, Files.isSymbolicLink(p) ? "link" : Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS) ? "dir"
                            : HexFormat.of().formatHex(Files.readAllBytes(p)));
                }
            }
        }
        return out;
    }

    private interface Write {
        void run(Hg hg, Path work) throws Exception;
    }

    private static void refused(Write write) throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("fold");
        try {
            Path dst = scene(work);
            Map<String, String> before = store(dst);
            try (Hg hg = Hg.open(dst, options())) {
                assertThatThrownBy(() -> write.run(hg, work)).hasMessageContaining("cannot keep two files");
            }
            assertThat(store(dst)).isEqualTo(before);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void commit_은_거절한다() throws Exception {
        refused((hg, work) -> {
            var tip = hg.tip().call();
            NodeId parent = tip;
            hg.commit().setParent(new ParentSpec.Node(parent)).setUser(USER).setMessage("two").setDate(WHEN)
                    .addChange(new FileChange.Put("A", FileContent.of("upper\n".getBytes(StandardCharsets.UTF_8)), null)).call();
        });
    }

    @Test
    void unbundle_은_거절한다() throws Exception {
        refused((hg, work) -> hg.unbundle().setSource(work.resolve("b.hg")).call());
    }

    @Test
    void pull_은_거절한다() throws Exception {
        refused((hg, work) -> hg.pull().setSource(work.resolve("src").toString()).call());
    }

    /** The shape of a case-folding file system: it answers that the file exists, yet the directory listing does not contain that name. */
    @Test
    void 목록에_없는_이름으로_있는_파일은_거절한다() throws Exception {
        Path work = SafeFiles.newTempDir("fold2");
        try {
            Path dir = Files.createDirectories(work.resolve("data"));
            Files.writeString(dir.resolve("A.i"), "x");
            Files.writeString(dir.resolve("b.i"), "x");
            FlatNameGuard folding = new FlatNameGuard(work, d -> d.equals(work) ? List.of("data") : List.of("a.i", "b.i"));
            assertThatThrownBy(() -> folding.check(dir.resolve("A.i"))).hasMessageContaining("cannot keep two files");
            folding.check(dir.resolve("b.i"));
            folding.check(dir.resolve("new.i"));
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** A file whose directory name differs only in spelling, but which is of this name, is accepted (S01 F-10c): whether two different paths are one file is judged by the transaction-side guard from history. */
    @Test
    void data_아래_폴더_철자만_다른_파일은_받는다() throws Exception {
        Path work = SafeFiles.newTempDir("fold4");
        try {
            Path dir = Files.createDirectories(work.resolve("data/d"));
            Files.writeString(dir.resolve("f.i"), "x");
            FlatNameGuard folding = new FlatNameGuard(work,
                    d -> d.equals(work) ? List.of("data") : d.equals(work.resolve("data")) ? List.of("D") : List.of("f.i"));
            folding.check(dir.resolve("f.i"));
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** Two separate files on a case-sensitive file system are accepted as they are. */
    @Test
    void 따로_있는_두_파일은_받는다() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("fold3");
        try {
            Path dst = scene(work);
            Files.delete(dst.resolve(".hg/data/A.i"));
            try (Hg hg = Hg.open(dst, options())) {
                hg.unbundle().setSource(work.resolve("b.hg")).call();
            }
            hg(dst, "verify", "-q");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
