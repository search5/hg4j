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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.spi.ContentFilter;
import io.github.search5.hg4j.spi.ContentFilters;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S14 C-46 content filters: applied only when the request turns them on (off by default). The built-in eol conversion ({@code .hgeol}) is done by
 * the library, any other conversion is an application-supplied Java callback, and {@code [encode]} commands from the configuration are never
 * executed. The behavior of the built-in eol conversion was derived from observing the eol extension of real hg 7.2 (black box).
 */
class S14ContentFilterApiTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static FileContent bytes(String s) {
        return FileContent.of(s.getBytes(StandardCharsets.ISO_8859_1));
    }

    private static FileChange put(String path, String content) {
        return new FileChange.Put(path, bytes(content), null);
    }

    private static byte[] cat(Path dir, String node, String path) throws Exception {
        return TestHg.run(dir, "cat", "-r", node, path).out().getBytes(StandardCharsets.ISO_8859_1);
    }

    private static String latin(byte[] b) {
        return new String(b, StandardCharsets.ISO_8859_1);
    }

    private static final String HGEOL = "[patterns]\n**.sh = LF\n**.bat = CRLF\n**.bin = BIN\n**.txt = native\nMakefile = LF\n\n"
            + "[repository]\nnative = LF\n";

    /** Setup step run against an open handle, given the node of the first commit. */
    private interface Setup {
        void run(Hg hg, String firstNode) throws Exception;
    }

    private static Path newRepo(Path work) throws Exception {
        Path dir = work.resolve("r");
        try (Hg hg = Hg.init().setDirectory(dir).setOptions(options()).call()) {
            hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("base").setDate(WHEN).setAllowEmpty(true).call();
        }
        return dir;
    }

    private static String commit(Path dir, ContentFilters filters, FileChange... changes) throws Exception {
        try (Hg hg = Hg.open(dir, options())) {
            var c = hg.commit().setParent(new ParentSpec.Node(io.github.search5.hg4j.NodeId.fromHex(tip(dir)))).setUser(USER).setMessage("m").setDate(WHEN);
            for (FileChange f : changes) {
                c.addChange(f);
            }
            if (filters != null) {
                c.setContentFilters(filters);
            }
            return c.call().node().toHex();
        }
    }

    private static String tip(Path dir) throws Exception {
        return TestHg.run(dir, "log", "-r", "tip", "-T", "{node}").out();
    }

    @Test
    void 기본은_필터를_적용하지_않고_받은_바이트를_그대로_저장한다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("filter");
        try {
            Path dir = newRepo(work);
            String n = commit(dir, null, put(".hgeol", HGEOL), put("a.txt", "a\r\nb\r\n"));
            assertThat(latin(cat(dir, n, "a.txt"))).isEqualTo("a\r\nb\r\n");
            ContentFilters off = ContentFilters.builder().build();
            assertThat(off.builtinEol()).isFalse();
            assertThat(off.rules()).isEmpty();
            String m = commit(dir, off, put("b.txt", "a\r\nb\r\n"));
            assertThat(latin(cat(dir, m, "b.txt"))).isEqualTo("a\r\nb\r\n");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 내장_eol_은_hgeol_의_규칙대로_저장_형태로_바꾼다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("filter");
        try {
            Path dir = newRepo(work);
            ContentFilters eol = ContentFilters.builder().builtinEol(true).build();
            // the .hgeol uploaded by the same request is used (the one in the resulting manifest, same policy as S09 D-1)
            String n = commit(dir, eol, put(".hgeol", HGEOL), put("a.txt", "a\r\nb\r\n"), put("b.bat", "a\nb\n"), put("c.sh", "a\r\nb\r\n"),
                    put("d.bin", "a\r\nb\r\n"), put("nonl.txt", "a\r\nb"), put("cr.txt", "a\r\r\nb\r"), put("nul.txt", "a\0\r\nb\r\n"),
                    put("Makefile", "a\r\n"), put("sub/x.txt", "a\r\n"), put("sub/Makefile", "a\r\n"), put("lnk.txt", "t\r\n"));
            assertThat(latin(cat(dir, n, "a.txt"))).isEqualTo("a\nb\n");
            assertThat(latin(cat(dir, n, "b.bat"))).isEqualTo("a\r\nb\r\n");
            assertThat(latin(cat(dir, n, "c.sh"))).isEqualTo("a\nb\n");
            assertThat(latin(cat(dir, n, "d.bin"))).isEqualTo("a\r\nb\r\n");
            assertThat(latin(cat(dir, n, "nonl.txt"))).isEqualTo("a\nb");
            assertThat(latin(cat(dir, n, "cr.txt"))).isEqualTo("a\nb\r");
            assertThat(latin(cat(dir, n, "nul.txt"))).isEqualTo("a\0\r\nb\r\n");
            assertThat(latin(cat(dir, n, "Makefile"))).isEqualTo("a\n");
            assertThat(latin(cat(dir, n, "sub/x.txt"))).isEqualTo("a\n");
            assertThat(latin(cat(dir, n, "sub/Makefile"))).isEqualTo("a\r\n"); // a pattern without a prefix is anchored at the root
            assertThat(latin(cat(dir, n, ".hgeol"))).isEqualTo(HGEOL); // .hgeol itself matches none of the patterns
            TestHg.Out v = TestHg.run(dir, "verify", "-q");
            assertThat(v.rc()).as(v.out()).isZero();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void hgeol_이_없으면_부모의_hgeol_을_쓰고_둘_다_없으면_바꾸지_않는다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("filter");
        try {
            Path dir = newRepo(work);
            ContentFilters eol = ContentFilters.builder().builtinEol(true).build();
            String none = commit(dir, eol, put("a.txt", "a\r\n"));
            assertThat(latin(cat(dir, none, "a.txt"))).isEqualTo("a\r\n");
            commit(dir, null, put(".hgeol", HGEOL));
            String n = commit(dir, eol, put("b.txt", "a\r\n"));
            assertThat(latin(cat(dir, n, "b.txt"))).isEqualTo("a\n");
            // when the same request deletes .hgeol there are no rules
            String gone = commit(dir, eol, new FileChange.Delete(".hgeol"), put("c.txt", "a\r\n"));
            assertThat(latin(cat(dir, gone, "c.txt"))).isEqualTo("a\r\n");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 줄_끝이_섞인_글은_기본으로_거절하고_only_consistent_끄면_바꾼다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("filter");
        try {
            Path dir = newRepo(work);
            ContentFilters eol = ContentFilters.builder().builtinEol(true).build();
            String before = tip(dir);
            assertThatThrownBy(() -> commit(dir, eol, put(".hgeol", HGEOL), put("m.txt", "a\r\nb\nc\r\n")))
                    .isInstanceOfSatisfying(HgRejectedException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.FILTER));
            assertThat(tip(dir)).isEqualTo(before);
            // binary content (containing NUL) is left alone even when line endings are mixed
            String bin = commit(dir, eol, put(".hgeol", HGEOL), put("b.txt", "a\0\r\nb\n"));
            assertThat(latin(cat(dir, bin, "b.txt"))).isEqualTo("a\0\r\nb\n");
            String off = "[patterns]\n**.txt = native\n**.crlf = CRLF\n\n[eol]\nonly-consistent = False\nfix-trailing-newline = True\n";
            String n = commit(dir, eol, put(".hgeol", off), put("m.txt", "a\r\nb\nc\r\n"), put("n.txt", "a\r\nb"), put("o.crlf", "a\nb"));
            assertThat(latin(cat(dir, n, "m.txt"))).isEqualTo("a\nb\nc\n");
            assertThat(latin(cat(dir, n, "n.txt"))).isEqualTo("a\nb\n");
            assertThat(latin(cat(dir, n, "o.crlf"))).isEqualTo("a\r\nb\r\n");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 같은_모양이_두_번_나오면_뒤의_값이_이긴다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("filter");
        try {
            Path dir = newRepo(work);
            ContentFilters eol = ContentFilters.builder().builtinEol(true).build();
            String n = commit(dir, eol, put(".hgeol", "[patterns]\n**.txt = LF\n**.txt = CRLF\n**.dat = weird\n"), put("a.txt", "a\n"),
                    put("b.dat", "a\r\n"));
            assertThat(latin(cat(dir, n, "a.txt"))).isEqualTo("a\r\n"); // as observed in real hg: for a repeated key the later value wins
            assertThat(latin(cat(dir, n, "b.dat"))).isEqualTo("a\r\n"); // an unknown value is ignored
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 링크_대상의_글에도_내장_eol_을_적용하고_요청이_지운_hgeol_은_부모의_것을_쓰지_않는다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("filter");
        try {
            Path dir = newRepo(work);
            ContentFilters eol = ContentFilters.builder().builtinEol(true).build();
            String n = commit(dir, eol, put(".hgeol", "[patterns]\n** = LF\n"),
                    new FileChange.Put("ln", bytes("tgt\r\n"), io.github.search5.hg4j.write.FileMode.SYMLINK));
            assertThat(latin(cat(dir, n, "ln"))).isEqualTo("tgt\n");
            // another file sent together with a deleted .hgeol: the parent's rules are not used
            String g = commit(dir, eol, new FileChange.Delete(".hgeol"), put("d.txt", "a\r\n"));
            assertThat(latin(cat(dir, g, "d.txt"))).isEqualTo("a\r\n");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void hgeol_의_re_모양과_native_가_CRLF_인_저장소() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("filter");
        try {
            Path dir = newRepo(work);
            ContentFilters eol = ContentFilters.builder().builtinEol(true).build();
            String n = commit(dir, eol, put(".hgeol", "[patterns]\nre:^x.*\\.y$ = LF\n**.txt = native\n\n[repository]\nnative = CRLF\n"),
                    put("xa.y", "a\r\n"), put("sub/xb.y", "a\r\n"), put("a.txt", "a\n"));
            assertThat(latin(cat(dir, n, "xa.y"))).isEqualTo("a\n");
            assertThat(latin(cat(dir, n, "sub/xb.y"))).isEqualTo("a\r\n"); // the regular expression is anchored at the root by ^
            assertThat(latin(cat(dir, n, "a.txt"))).isEqualTo("a\r\n");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 저장소_설정의_eol_절도_읽는다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("filter");
        try {
            Path dir = newRepo(work);
            Files.writeString(dir.resolve(".hg/hgrc"), "[eol]\nonly-consistent = False\nfix-trailing-newline = True\n");
            ContentFilters eol = ContentFilters.builder().builtinEol(true).build();
            String n = commit(dir, eol, put(".hgeol", "[patterns]\n**.txt = native\n"), put("empty.txt", ""), put("m.txt", "a\r\nb\nc"),
                    put("cr.txt", "a\r"));
            assertThat(latin(cat(dir, n, "empty.txt"))).isEmpty();
            assertThat(latin(cat(dir, n, "m.txt"))).isEqualTo("a\nb\nc\n");
            assertThat(latin(cat(dir, n, "cr.txt"))).isEqualTo("a\n");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 이름_바꾸기와_복사는_내용을_준_경우에만_필터를_거친다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("filter");
        try {
            Path dir = newRepo(work);
            commit(dir, null, put(".hgeol", HGEOL), put("a.txt", "a\r\n"), put("b.txt", "b\r\n"));
            ContentFilters eol = ContentFilters.builder().builtinEol(true).build();
            String n = commit(dir, eol, new FileChange.Rename("a.txt", "c.txt", null, null),
                    new FileChange.Copy("b.txt", "d.txt", bytes("x\r\n"), null));
            assertThat(latin(cat(dir, n, "c.txt"))).isEqualTo("a\r\n"); // the parent's content is kept, not the supplied input
            assertThat(latin(cat(dir, n, "d.txt"))).isEqualTo("x\n");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 응용의_콜백은_패턴에_맞는_파일마다_추가한_순서로_이어_적용된다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("filter");
        try {
            Path dir = newRepo(work);
            List<String> seen = new ArrayList<>();
            ContentFilter upper = (path, in, out) -> {
                seen.add("U:" + path);
                out.write(new String(in.readAllBytes(), StandardCharsets.ISO_8859_1).toUpperCase().getBytes(StandardCharsets.ISO_8859_1));
            };
            ContentFilter bang = (path, in, out) -> {
                seen.add("B:" + path);
                out.write(in.readAllBytes());
                out.write('!');
            };
            ContentFilters f = ContentFilters.builder().add("glob:**.sql", upper).add("glob:d/a.sql", bang).add("glob:**.nomatch", bang).build();
            assertThat(f.rules()).hasSize(3);
            String n = commit(dir, f, put("a.sql", "select\n"), put("d/a.sql", "from\n"), put("x.txt", "keep\n"));
            assertThat(latin(cat(dir, n, "a.sql"))).isEqualTo("SELECT\n");
            assertThat(latin(cat(dir, n, "d/a.sql"))).isEqualTo("FROM\n!");
            assertThat(latin(cat(dir, n, "x.txt"))).isEqualTo("keep\n");
            assertThat(seen).containsExactlyInAnyOrder("U:a.sql", "U:d/a.sql", "B:d/a.sql");
            assertThat(seen.indexOf("U:d/a.sql")).isLessThan(seen.indexOf("B:d/a.sql"));
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 콜백이_던진_예외는_FILTER_거절이고_저장소는_그대로다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("filter");
        try {
            Path dir = newRepo(work);
            String before = tip(dir);
            ContentFilter bad = (path, in, out) -> {
                throw new IOException("boom");
            };
            ContentFilters f = ContentFilters.builder().add("glob:**", bad).build();
            assertThatThrownBy(() -> commit(dir, f, put("a.txt", "a\n"))).isInstanceOfSatisfying(HgRejectedException.class,
                    e -> assertThat(e.kind()).isEqualTo(HgErrorKind.FILTER));
            ContentFilter rt = (path, in, out) -> {
                throw new IllegalStateException("boom");
            };
            ContentFilters g = ContentFilters.builder().add("glob:**", rt).build();
            assertThatThrownBy(() -> commit(dir, g, put("a.txt", "a\n"))).isInstanceOfSatisfying(HgRejectedException.class,
                    e -> assertThat(e.kind()).isEqualTo(HgErrorKind.FILTER));
            assertThat(tip(dir)).isEqualTo(before);
            try (var s = Files.list(dir.resolve(".hg"))) {
                assertThat(s.map(p -> p.getFileName().toString()).toList()).noneMatch(n -> n.startsWith("scratch-"));
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 틀린_패턴은_USAGE_거절이다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("filter");
        try {
            Path dir = newRepo(work);
            ContentFilters f = ContentFilters.builder().add("re:(", (p, i, o) -> o.write(i.readAllBytes())).build();
            assertThatThrownBy(() -> commit(dir, f, put("a.txt", "a\n"))).isInstanceOfSatisfying(HgRejectedException.class,
                    e -> assertThat(e.kind()).isEqualTo(HgErrorKind.USAGE));
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 설정의_encode_명령은_필터를_켜도_읽거나_실행하지_않는다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("filter");
        try {
            Path dir = newRepo(work);
            Path marker = work.resolve("ran");
            Files.writeString(dir.resolve(".hg/hgrc"), "[encode]\n**.txt = pipe: touch " + marker + "; tr a-z A-Z\n"
                    + "[patterns]\n**.txt = LF\n");
            ContentFilters eol = ContentFilters.builder().builtinEol(true).build();
            String n = commit(dir, eol, put("a.txt", "abc\r\n"));
            assertThat(Files.exists(marker)).isFalse();
            assertThat(latin(cat(dir, n, "a.txt"))).isEqualTo("abc\r\n"); // there is no .hgeol and [patterns] from the configuration is not read
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
