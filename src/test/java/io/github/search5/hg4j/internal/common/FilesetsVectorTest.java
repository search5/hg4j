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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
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

/** S16 4.3: the 322 reference {@code filesets} cases, the 18 {@code filters} cases that use {@code set:}, and the M-6e implementation tests. */
class FilesetsVectorTest {
    private static TreeSet<String> select(FileMatcher m, Filesets.Revision rev) {
        TreeSet<String> out = new TreeSet<>();
        for (byte[] p : rev.paths()) {
            if (m.matches(p)) {
                out.add(Hex.encode(p));
            }
        }
        return out;
    }

    @Test
    void 정답_filesets_322건은_맞는_파일_목록과_식_오류가_같다() throws Exception {
        Map<String, FixtureRevision> revs = FixtureRevision.filesetRepo(Json.map(RepoManifests.raw().get("fileset")));
        List<Object> cases = S16Expected.list("filesets");
        List<String> wrong = new ArrayList<>();
        for (Object o : cases) {
            Map<String, Object> c = Json.map(o);
            String expr = Json.str(c.get("expr"));
            Filesets.Revision rev = revs.get(String.valueOf(Json.num(c.get("rev"))));
            boolean expectError = Json.num(c.get("rc")) == 255;
            try {
                FileMatcher m = Filesets.matcher(expr, rev, null);
                TreeSet<String> got = select(m, rev);
                TreeSet<String> want = new TreeSet<>();
                for (Object f : Json.list(c.get("files"))) {
                    want.add(Json.str(f));
                }
                if (expectError) {
                    wrong.add(Json.str(c.get("id")) + " 오류여야 함");
                } else if (!got.equals(want) && !Json.str(c.get("id")).equals("portable()@1")) {
                    // The reference for portable()@1 reflects an hg bug with names that differ only in case, so it is skipped (S16 M-6a)
                    wrong.add(Json.str(c.get("id")) + " 기대 " + render(want) + " 실제 " + render(got));
                }
            } catch (HgInputException e) {
                if (!expectError) {
                    wrong.add(Json.str(c.get("id")) + " 뜻밖의 오류 " + e.getMessage());
                }
            }
        }
        assertThat(cases).hasSize(322);
        assertThat(wrong).as("틀린 식 %d/%d", wrong.size(), cases.size()).isEmpty();
    }

    private static String render(TreeSet<String> hex) {
        List<String> names = new ArrayList<>();
        for (String h : hex) {
            names.add(new String(Hex.decode(h), StandardCharsets.ISO_8859_1));
        }
        return names.toString();
    }

    @Test
    void 정답_filters_의_set_사례_18건은_포함_제외_결과와_거절이_같다() throws Exception {
        Map<String, Object> filters = S16Expected.map("filters");
        Path base = Vectors.bundle("S16", "repos.tar.xz").freshCopy("patterns");
        try {
            Path repo = base.resolve("patterns");
            FixtureRevision rev = FixtureRevision.patternsRepo(RepoManifests.raw().get("patterns-full"));
            int total = 0;
            List<String> wrong = new ArrayList<>();
            for (Object o : Json.list(filters.get("cases"))) {
                Map<String, Object> c = Json.map(o);
                List<String> inc = new ArrayList<>();
                List<String> exc = new ArrayList<>();
                Json.list(c.get("include")).forEach(x -> inc.add(Json.str(x)));
                Json.list(c.get("exclude")).forEach(x -> exc.add(Json.str(x)));
                if (!String.join(" ", inc).contains("set:") && !String.join(" ", exc).contains("set:")) {
                    continue;
                }
                total++;
                boolean refuse = c.containsKey("refuse");
                try {
                    FileMatcher m = FilePatterns.includeExclude(repo, inc, exc, expr -> Filesets.matcher(expr, rev, repo));
                    TreeSet<String> got = select(m, rev);
                    TreeSet<String> want = new TreeSet<>();
                    if (!refuse) {
                        Json.list(c.get("files")).forEach(x -> want.add(Json.str(x)));
                    }
                    if (refuse) {
                        wrong.add(inc + " - " + exc + " 거절해야 함");
                    } else if (!got.equals(want)) {
                        wrong.add(inc + " - " + exc + " 기대 " + want.size() + "개, 실제 " + got.size() + "개");
                    }
                } catch (HgInputException e) {
                    if (!refuse) {
                        wrong.add(inc + " - " + exc + " 뜻밖의 오류 " + e.getMessage());
                    }
                }
            }
            assertThat(total).isEqualTo(18);
            assertThat(wrong).isEmpty();
        } finally {
            SafeFiles.deleteTree(base);
        }
    }

    @Test
    void 깊게_겹친_괄호와_긴_연결도_모양_오류_또는_자원_오류로_끝난다() throws Exception {
        Filesets.Revision rev = FixtureRevision.patternsRepo(RepoManifests.raw().get("patterns-full"));
        String deep = "(".repeat(200_000) + "binary()" + ")".repeat(200_000);
        assertThatThrownBy(() -> Filesets.matcher(deep, rev, null)).isInstanceOf(HgInputException.class);
        String chain = "binary()" + " or binary()".repeat(200_000);
        assertThatThrownBy(() -> select(Filesets.matcher(chain, rev, null), rev)).isInstanceOf(HgInputException.class);
    }

    @Test
    void 이름만_있고_괄호가_없는_술어_이름은_파일_이름_모양이다() throws Exception {
        Map<String, FixtureRevision> revs = FixtureRevision.filesetRepo(Json.map(RepoManifests.raw().get("fileset")));
        Filesets.Revision r1 = revs.get("1");
        assertThat(select(Filesets.matcher("keep", r1, null), r1)).hasSize(1);
        assertThat(select(Filesets.matcher("binary", r1, null), r1)).isEmpty();
        assertThat(select(Filesets.matcher("''", r1, null), r1)).hasSize(19);
    }

    @Test
    void 창보다_큰_파일은_흘려_대조하고_끝의_일치도_찾는다() throws Exception {
        long zeros = 40L * 1024 * 1024; // larger than the 32 MiB window
        VirtualRevision rev = new VirtualRevision(zeros, "needle\n".getBytes(StandardCharsets.ISO_8859_1));
        assertThat(select(Filesets.matcher("grep('needle')", rev, null), rev)).hasSize(1);
        assertThat(select(Filesets.matcher("grep('needle$')", rev, null), rev)).hasSize(1);
        assertThat(select(Filesets.matcher("grep('^needle')", rev, null), rev)).isEmpty(); // ^ matches only at the start of the file
        assertThat(select(Filesets.matcher("grep('absent')", rev, null), rev)).isEmpty();
        assertThat(select(Filesets.matcher("size('>32m')", rev, null), rev)).hasSize(1);
    }

    @Test
    void 정규식_단계_상한을_넘으면_자원_한도_오류이고_파일_이름은_알리되_내용은_싣지_않는다() {
        // Backtracking of (a|aa)+\\1b grows exponentially
        byte[] content = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa!".getBytes(StandardCharsets.ISO_8859_1);
        Filesets.Revision rev = new ContentRevision("f.txt", content);
        assertThatThrownBy(() -> select(Filesets.matcher("grep(r'(a|aa)+\\1b')", rev, null), rev))
            .isInstanceOfSatisfying(HgInputException.class, e -> {
                assertThat(e.kind()).isEqualTo(HgInputException.Kind.RESOURCE);
                assertThat(e.getMessage()).contains("f.txt").doesNotContain("aaaa");
            });
    }

    /** M-6f (observed from hg 7.2): an upper-case {@code R} prefix is an {@code invalid token}, and a hex escape with fewer than two digits is an error. */
    @Test
    void 대문자_R_접두와_짧은_16진_탈출은_오류다() throws Exception {
        Filesets.Revision rev = FixtureRevision.patternsRepo(RepoManifests.raw().get("patterns-full"));
        assertThatThrownBy(() -> Filesets.matcher("R\"a\"", rev, null)).isInstanceOf(HgInputException.class).hasMessageContaining("invalid token");
        assertThatThrownBy(() -> Filesets.matcher("\"\\x7\"", rev, null)).isInstanceOf(HgInputException.class).hasMessageContaining("invalid \\x escape");
    }

    /** A revision holding a single file. */
    private static final class ContentRevision implements Filesets.Revision {
        private final String name;
        private final byte[] data;

        ContentRevision(String name, byte[] data) {
            this.name = name;
            this.data = data;
        }

        @Override
        public List<byte[]> paths() {
            return List.of(name.getBytes(StandardCharsets.ISO_8859_1));
        }

        @Override
        public String flag(byte[] path) {
            return "";
        }

        @Override
        public long size(byte[] path) {
            return data.length;
        }

        @Override
        public InputStream open(byte[] path) {
            return new ByteArrayInputStream(data);
        }

        @Override
        public String contentId(byte[] path) {
            return "x";
        }

        @Override
        public byte[] copySource(byte[] path) {
            return null;
        }

        @Override
        public Filesets.Revision parent() {
            return FixtureRevision.EMPTY;
        }

        @Override
        public Filesets.Revision resolve(String n) {
            throw new HgInputException(HgInputException.Kind.INVALID_PATTERN, "unknown revision");
        }
    }

    @Test
    void 정규식_오류는_파일을_읽기_전에_낸다() {
        Filesets.Revision rev = new Filesets.Revision() {
            @Override
            public List<byte[]> paths() {
                throw new AssertionError("식을 해석하는 동안 파일 목록을 읽으면 안 됨");
            }

            @Override
            public String flag(byte[] path) {
                throw new AssertionError();
            }

            @Override
            public long size(byte[] path) {
                throw new AssertionError();
            }

            @Override
            public InputStream open(byte[] path) throws IOException {
                throw new AssertionError();
            }

            @Override
            public String contentId(byte[] path) {
                throw new AssertionError();
            }

            @Override
            public byte[] copySource(byte[] path) {
                throw new AssertionError();
            }

            @Override
            public Filesets.Revision parent() {
                throw new AssertionError();
            }

            @Override
            public Filesets.Revision resolve(String name) {
                throw new AssertionError();
            }
        };
        assertThatThrownBy(() -> Filesets.matcher("grep('(')", rev, null)).isInstanceOf(HgInputException.class);
        assertThatThrownBy(() -> Filesets.matcher("binary() or grep('a**')", rev, null)).isInstanceOf(HgInputException.class);
        assertThat(Files.exists(Path.of("/nonexistent-s16"))).isFalse();
    }
}
