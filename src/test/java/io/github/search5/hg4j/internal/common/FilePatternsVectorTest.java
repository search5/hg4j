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
package io.github.search5.hg4j.internal.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import vectors.Hex;
import vectors.Json;
import vectors.SafeFiles;
import vectors.Vectors;

/** S16 section 4: the 90 reference {@code patterns} cases, the 87 {@code filters} cases (those containing {@code set:} are covered by the fileset tests), and the pattern-file rules. */
class FilePatternsVectorTest {
    private static List<String> strings(Object o) {
        List<String> out = new ArrayList<>();
        for (Object x : Json.list(o)) {
            out.add(Json.str(x));
        }
        return out;
    }

    private static TreeSet<String> select(FileMatcher m, List<byte[]> files) {
        TreeSet<String> out = new TreeSet<>();
        for (byte[] f : files) {
            if (m.matches(f)) {
                out.add(Hex.encode(f));
            }
        }
        return out;
    }

    private static TreeSet<String> expected(Object files) {
        return new TreeSet<>(strings(files));
    }

    @Test
    void 정답_patterns_90건은_맞는_경로_목록과_오류가_같다() throws Exception {
        List<Object> cases = S16Expected.list("patterns");
        List<String> wrong = new ArrayList<>();
        for (Object o : cases) {
            Map<String, Object> c = Json.map(o);
            String repo = c.containsKey("repo") ? Json.str(c.get("repo")) : "patterns";
            List<byte[]> files = RepoManifests.files(repo);
            List<String> includes = c.containsKey("pattern") ? List.of(Json.str(c.get("pattern"))) : strings(c.get("include"));
            List<String> excludes = c.containsKey("pattern") ? List.of() : strings(c.get("exclude"));
            boolean pathArg = c.containsKey("pattern") || (includes.size() == 1 && excludes.isEmpty());
            boolean expectError = Json.num(c.get("rc")) == 255;
            String label = includes + " - " + excludes;
            try {
                FileMatcher m = pathArg ? FilePatterns.pathArguments(null, includes, null)
                    : FilePatterns.includeExclude(null, includes, excludes, null);
                TreeSet<String> got = select(m, files);
                if (expectError) {
                    wrong.add(label + " 오류여야 함");
                } else if (!got.equals(expected(c.get("files")))) {
                    wrong.add(label + " 기대 " + expected(c.get("files")).size() + "개, 실제 " + got.size() + "개");
                }
            } catch (HgInputException e) {
                if (!expectError) {
                    wrong.add(label + " 뜻밖의 오류 " + e.getMessage());
                }
            }
        }
        assertThat(cases).hasSize(90);
        assertThat(wrong).as("틀린 모양 %d/%d", wrong.size(), cases.size()).isEmpty();
    }

    /** Places the reference {@code patfiles} inside a repository copy and creates the {@code outside} file next to the repository. */
    private static Path prepareFilterRepo(Map<String, Object> filters) throws IOException {
        Path base = Vectors.bundle("S16", "repos.tar.xz").freshCopy("patterns");
        Path repo = base.resolve("patterns");
        Files.write(base.resolve("outside"), Hex.decode(Json.str(filters.get("outside"))));
        for (Map.Entry<String, Object> e : Json.map(filters.get("patfiles")).entrySet()) {
            Path f = repo.resolve(e.getKey());
            Files.createDirectories(f.getParent());
            if (e.getValue() instanceof List<?> link) {
                Files.createSymbolicLink(f, Path.of((String) link.get(1)));
            } else {
                Files.write(f, Hex.decode((String) e.getValue()));
            }
        }
        return base;
    }

    @Test
    void 정답_filters_중_set_이_없는_사례는_포함_제외_결과와_거절이_같다() throws Exception {
        Map<String, Object> filters = S16Expected.map("filters");
        Path base = prepareFilterRepo(filters);
        try {
            Path repo = base.resolve("patterns");
            List<byte[]> files = RepoManifests.files("patterns");
            int total = 0;
            List<String> wrong = new ArrayList<>();
            for (Object o : Json.list(filters.get("cases"))) {
                Map<String, Object> c = Json.map(o);
                List<String> inc = strings(c.get("include"));
                List<String> exc = strings(c.get("exclude"));
                if (String.join(" ", inc).contains("set:") || String.join(" ", exc).contains("set:")) {
                    continue;
                }
                total++;
                String label = inc + " - " + exc;
                boolean refuse = c.containsKey("refuse");
                try {
                    FileMatcher m = FilePatterns.includeExclude(repo, inc, exc, null);
                    TreeSet<String> got = select(m, files);
                    if (refuse) {
                        wrong.add(label + " 거절해야 함");
                    } else if (!got.equals(expected(c.get("files")))) {
                        wrong.add(label + " 기대 " + expected(c.get("files")).size() + "개, 실제 " + got.size() + "개");
                    }
                } catch (HgInputException e) {
                    if (!refuse) {
                        wrong.add(label + " 뜻밖의 오류 " + e.getMessage());
                    }
                }
            }
            assertThat(total).isEqualTo(87 - 18);
            assertThat(wrong).as("틀린 filters %d/%d", wrong.size(), total).isEmpty();
        } finally {
            SafeFiles.deleteTree(base);
        }
    }

    @Test
    void 오류_글에_서버의_절대_경로를_싣지_않는다() throws Exception {
        Map<String, Object> filters = S16Expected.map("filters");
        Path base = prepareFilterRepo(filters);
        try {
            Path repo = base.resolve("patterns");
            for (String p : List.of("listfile:pf/nosuch", "include:pf/out-link", "listfile:pf/lloop", "glob:{a", "../x")) {
                assertThatThrownBy(() -> FilePatterns.includeExclude(repo, List.of(p), List.of(), null))
                    .isInstanceOf(HgInputException.class)
                    .satisfies(e -> assertThat(e.getMessage()).doesNotContain(base.toString()).doesNotContain("/tmp"));
            }
        } finally {
            SafeFiles.deleteTree(base);
        }
    }

    @Test
    void 모양_파일_상한_초과는_자원_한도_오류이고_순환은_모양_오류다() throws Exception {
        Path base = SafeFiles.newTempDir("pf-limits-");
        try {
            Path repo = Files.createDirectory(base.resolve("r"));
            Files.createDirectory(repo.resolve(".hg"));
            byte[] big = new byte[(1 << 20) + 1];
            java.util.Arrays.fill(big, (byte) 'a');
            Files.write(repo.resolve("big"), big);
            assertThatThrownBy(() -> FilePatterns.includeExclude(repo, List.of("listfile:big"), List.of(), null))
                .isInstanceOfSatisfying(HgInputException.class,
                    e -> assertThat(e.kind()).isEqualTo(HgInputException.Kind.RESOURCE));
            // 20 levels of nesting (exceeds the limit of 16)
            for (int i = 0; i < 20; i++) {
                Files.writeString(repo.resolve("n" + i), "include:n" + (i + 1) + "\n");
            }
            Files.writeString(repo.resolve("n20"), "a\n");
            assertThatThrownBy(() -> FilePatterns.includeExclude(repo, List.of("include:n0"), List.of(), null))
                .isInstanceOfSatisfying(HgInputException.class,
                    e -> assertThat(e.kind()).isEqualTo(HgInputException.Kind.RESOURCE));
            // FIFOs, directories and devices are not regular files
            Files.createDirectory(repo.resolve("adir"));
            assertThatThrownBy(() -> FilePatterns.includeExclude(repo, List.of("listfile:adir"), List.of(), null))
                .isInstanceOf(HgInputException.class);
        } finally {
            SafeFiles.deleteTree(base);
        }
    }

    @Test
    void 모양_파일의_syntax_해석은_명세_M10_과_같다() throws Exception {
        Path base = SafeFiles.newTempDir("pf-syntax-");
        try {
            Path repo = Files.createDirectory(base.resolve("r"));
            Files.createDirectory(repo.resolve(".hg"));
            // An unknown syntax name is ignored and the previous syntax (here the default regular expression) stays in effect; {@code Syntax:} is an ordinary line
            Files.writeString(repo.resolve("f1"), "syntax: relglob\n\\.c$\nSyntax: glob\n");
            FileMatcher m = FilePatterns.includeExclude(repo, List.of("include:f1"), List.of(), null);
            assertThat(m.matches("dir/x.c".getBytes())).isTrue();
            assertThat(m.matches("x.cc".getBytes())).isFalse();
            // {@code glob} matches at any depth, while {@code rootglob} is anchored at the root
            Files.writeString(repo.resolve("f2"), "syntax: glob\n*.c\nsyntax: rootglob\n*.h\nsyntax:  re \nz$\n");
            m = FilePatterns.includeExclude(repo, List.of("include:f2"), List.of(), null);
            assertThat(m.matches("a/b/c.c".getBytes())).isTrue();
            assertThat(m.matches("a.h".getBytes())).isTrue();
            assertThat(m.matches("a/b.h".getBytes())).isFalse();
            assertThat(m.matches("a/xz".getBytes())).isTrue();
            // comments, an escaped {@code \#}, trailing whitespace and an empty file
            Files.writeString(repo.resolve("f3"), "# c\nsyntax: glob\na\\#b  # tail\n\n");
            m = FilePatterns.includeExclude(repo, List.of("include:f3"), List.of(), null);
            assertThat(m.matches("a#b".getBytes())).isTrue();
            Files.writeString(repo.resolve("f4"), "# only\n");
            m = FilePatterns.includeExclude(repo, List.of("include:f4"), List.of(), null);
            assertThat(m.matches("a".getBytes())).isFalse();
            m = FilePatterns.includeExclude(repo, List.of(), List.of("include:f4"), null);
            assertThat(m.matches("a".getBytes())).isTrue();
        } finally {
            SafeFiles.deleteTree(base);
        }
    }
}
