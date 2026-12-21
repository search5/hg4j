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

import io.github.search5.hg4j.internal.TestHg;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** Test coverage gaps in storage rules: S01 F-77 (hard links when appending to nodemap data) and S07 R-102 (growth of stored files). */
class GaptStoreRulesTest {
    private static void hg(Path cwd, String... args) throws Exception {
        TestHg.Out o = TestHg.run(cwd, args);
        assertThat(o.rc()).as(o.out()).isZero();
    }

    private static void commit(Path repo, String name, String text) throws Exception {
        Files.writeString(repo.resolve(name), text);
        hg(repo, "-R", repo.toString(), "--cwd", repo.toString(), "commit", "-Aqm", name, "-u", "t", "-d", "0 0");
    }

    private static Map<String, String> store(Path repo) throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        Path root = repo.resolve(".hg/store");
        try (Stream<Path> s = Files.walk(root)) {
            for (Path p : (Iterable<Path>) s.filter(Files::isRegularFile).sorted()::iterator) {
                out.put(root.relativize(p).toString(), java.util.HexFormat.of().formatHex(Files.readAllBytes(p)));
            }
        }
        return out;
    }

    @Test
    void F77_하드_링크로_나눠_가진_nodemap_데이터는_덧붙여도_다른_저장소에서_바뀌지_않는다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("gapt-f77");
        try {
            Path a = work.resolve("a");
            hg(work, "--config", "format.use-persistent-nodemap=yes", "--config", "storage.revlog.persistent-nodemap.slow-path=allow",
                    "init", a.toString());
            Files.writeString(a.resolve(".hg/hgrc"), "[storage]\nrevlog.persistent-nodemap.slow-path = allow\n");
            commit(a, "f", "1\n");
            commit(a, "g", "2\n");
            Path b = work.resolve("b");
            try (Stream<Path> s = Files.walk(a)) {
                for (Path p : (Iterable<Path>) s::iterator) {
                    Path to = b.resolve(a.relativize(p).toString());
                    if (Files.isDirectory(p)) {
                        Files.createDirectories(to);
                    } else {
                        Files.createLink(to, p);
                    }
                }
            }
            assertThat(store(a).keySet()).anyMatch(n -> n.endsWith(".nd"));
            Map<String, String> before = store(b);
            try (Hg h = Hg.open(a)) {
                h.commit().setParent(new io.github.search5.hg4j.write.ParentSpec.Node(h.tip().call()))
                        .setUser(new io.github.search5.hg4j.HgUser("t")).setMessage("h")
                        .addChange(new io.github.search5.hg4j.write.FileChange.Put("h",
                                io.github.search5.hg4j.FileContent.of(new byte[] {'3', '\n'}), null))
                        .call();
            }
            assertThat(store(a)).isNotEqualTo(before);
            assertThat(store(b)).isEqualTo(before);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static long storeBytes(Path repo) throws IOException {
        try (Stream<Path> s = Files.walk(repo.resolve(".hg/store"))) {
            return s.filter(p -> Files.isRegularFile(p) && !p.getFileName().toString().startsWith("undo")).mapToLong(p -> p.toFile().length()).sum();
        }
    }

    @Test
    void R102_받은_뒤의_저장_파일_크기는_hg_가_받은_것과_비슷하다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("gapt-r102");
        try {
            Path src = work.resolve("src");
            hg(work, "init", src.toString());
            StringBuilder text = new StringBuilder();
            for (int i = 0; i < 40; i++) {
                for (int k = 0; k < 20; k++) {
                    text.append("revision ").append(i).append(" line ").append(k).append(' ').append((i * 7919 + k * 104729) % 100003).append('\n');
                }
                commit(src, "f" + (i % 4), text.toString());
            }
            Path bundle = work.resolve("all.hg");
            hg(src, "-R", src.toString(), "bundle", "-q", "-a", "-t", "bzip2-v2", bundle.toString());
            Path real = work.resolve("real");
            hg(work, "init", real.toString());
            hg(real, "-R", real.toString(), "unbundle", "-q", bundle.toString());
            Path mine = work.resolve("mine");
            hg(work, "init", mine.toString());
            try (Hg h = Hg.open(mine)) {
                h.unbundle().setSource(bundle).call();
            }
            assertThat(storeBytes(mine)).isLessThanOrEqualTo(storeBytes(real) * 12 / 10);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
