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
package io.github.search5.hg4j.internal.lfs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.common.Filesets;
import io.github.search5.hg4j.internal.common.HgInputException;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Compares whether {@code lfs.track} and {@code .hglfs} condition expressions (S09 L-19, S16 M-6f) are rejected, and the error
 * text, with the commit failure of real hg 7.2. Word characters are also checked for {@code lfs.track} by inserting each ASCII symbol in turn.
 */
class LfsTrackErrorTextHgTest {
    private static List<String> expressions() {
        List<String> all = new ArrayList<>(List.of(
                "**.a{b", "**.a}b", "**.a\\b", "**.a*b", "**.a?b", "**.a[b", "**.a]b", "**/a", "**.a:b", "**:", "**a:b",
                "path:a:b", "path:a:", "path::", "path:", ":x", "x:", "a:b", "set:**.py", "glob:**.py", "re:x", "*.py", "txt",
                "binary()", "exec()", "grep('a')", "foo()", "size()", "size(\"zz\")", "size(1, 2)",
                "all() all()", "(all() all())", "(all()", "all())", "all() not", "all() and", "and all()", "()", "!", "-", "all() ||",
                "\"**.py", "all() ,", ",", "size(all())", "size(-1)", "'a'(b)", "r\"**.\\x70\"", "'path:'", "'a:b'", "'path:a:b'", "'**:'", "path:((a))", "path:((a)", "path:()",
                "path: a.py", "path :a.py", "path : a.py", "x : y", "**.py : all()", "a : ", ": a", "path:a :b", "path:(a)", "path:'a'", "'path:a':b", "a:'b'", "a:(b)", "x::y", "x:::", "**::a",
                "(:)", "(x:)", "(and)", "(all() and)", "(!)", "all( )", "all(", "all(,)", "size(", "size(1", "size(1,", "size(,1)", "size(1 2)", "size((1))", "size(!1)", "size(1-2)", "size(1 and 2)", "size(a:b)", "size(\">1\" )", "not", "not not", "all() | | all()", "all() & )", "all() -", ")", "(,)", "a,", "all(),all()", "size(all(), 1)", "none(a b)", "!(", "((", "))", "all() (", "(a)(", "x(", "x(y", "**.py(", "'x'(", "$", "all() $", "$ all(", "\"a\" \"b", "foo(1)", "foo($)"));
        // non-text after a prefix, and the position of \x
        all.addAll(List.of("**.py:all()", "path:(a or b)", "path:all()", "path:size(1)", "path:(not a)", "path:!a", "path:not a", "x:all()",
                "x:(a or b)", "*:()", "path:( )", "path:a(b)", "path:((a or b))", "path:(a, b)", "path:(x:y)", "path:(path:a)", "path:not a:b", "path:((a, b))", "path:not (a, b)", "path:(a, b) or (c, d)", "size((1,2))", "x:y or (a, b)", "(a, b) or x:y",
                "nosuch() or (a,b)", "(a,b) or nosuch()", "not (a,b)", "(a,b):c", "(a, b)",
                "path:(a):b", "path:(a)(b)", "path:all():b", "path:() :a", "path:()x", "path:() or a b", "nosuch() or path:()", "path:() or nosuch()",
                "x:y or path:()", "path:() or x:y", "size(path:())", "size(x:y)", "path:(a or", "path:(a or )", "path:(a b)", "path:(a))",
                "path:all(", "path:not", "path:-a", "path:(-a)", "path:-1", "path:,", "path:(,)", "path:(a,)", "not path:!a", "path:!a or x:y",
                "\"\\x\"", "\"ab\\x4\"", "size(\"\\xzz\")", "\"abc\\xg1\" or all()", "'a\\xq'", "  \"\\xq\"", "a or \"\\xq\"", "path:\"\\xq\"",
                "\"\u00e9\\xq\"", "\"\\x41\\xq\""));
        for (char c = 33; c < 127; c++) {
            if (c == '\'' || c == '"' || c == '#' || c == ';') {
                continue;
            }
            all.add("**.a" + c + "b");
        }
        all.add("**.a\u0001b");
        all.add("**.a\u007fb");
        return all;
    }

    @Test
    void theSameTextsInTheFilesetLanguage() throws Exception {
        assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("setperr-");
        try {
            Path repo = dir.resolve("r");
            assertThat(TestHg.run(dir, "init", repo.toString()).rc()).isZero();
            Files.writeString(repo.resolve("a.py"), "x\n");
            assertThat(TestHg.run(repo, "commit", "-A", "-m", "c", "-d", "1 0").rc()).isZero();
            StringBuilder diffs = new StringBuilder();
            for (String e : List.of("**.py : all()", "path:()", "path:(a or b)", "path:!a", "x:all()", "x:y or path:()", "path:() or x:y",
                    "nosuch() or path:()", "path:a(b)", "path:() :a", "size(path:())", "\"ab\\x4\"", "\"\u00e9\\xq\"")) {
                var run = TestHg.run(repo, "files", "set:" + e);
                String want = run.out().strip().replaceFirst("^hg: ", "");
                String got = "ok";
                try {
                    Filesets.matcher(e, null, repo);
                } catch (HgInputException x) {
                    got = String.valueOf(x.getMessage());
                }
                if (!want.equals(got)) {
                    diffs.append(e).append(" hg=").append(want).append(" ours=").append(got).append('\n');
                }
            }
            assertThat(diffs.toString()).isEmpty();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void theSameTextsForHglfs() throws Exception {
        assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("hglfserr-");
        try {
            Path repo = dir.resolve("r");
            assertThat(TestHg.run(dir, "init", repo.toString()).rc()).isZero();
            Files.writeString(repo.resolve(".hg/hgrc"), "[extensions]\nlfs=\n[lfs]\nusercache=" + dir.resolve("uc") + "\n");
            Files.writeString(repo.resolve("a.py"), "x\n");
            Files.writeString(repo.resolve(".hglfs"), "[track]\n");
            assertThat(TestHg.run(repo, "add", "a.py", ".hglfs").rc()).isZero();
            StringBuilder diffs = new StringBuilder();
            for (String e : List.of("path:()", "**.py : all()", "\"ab\\x4\"", "nosuch()", "(all(), none())", "x:y", "all() all()", "path:a:b")) {
                byte[] file = ("[track]\n** = " + e + "\n").getBytes(StandardCharsets.UTF_8);
                Files.write(repo.resolve(".hglfs"), file);
                var run = TestHg.run(repo, "commit", "-m", "c", "-d", "1 0");
                String want = run.out().strip()
                        .replaceFirst("^(abort|hg): parse error( in \\.hglfs)?( at \\d+)?: ", "").split("\n\\(see", 2)[0];
                String got = "ok";
                try {
                    LfsTrack.compile(file, null, null);
                } catch (RepoFormatException x) {
                    got = String.valueOf(x.getMessage()).replaceFirst("^parse error in \\.hglfs: ", "");
                }
                if (!want.equals(got)) {
                    diffs.append(e).append(" hg=").append(want).append(" ours=").append(got).append('\n');
                }
            }
            assertThat(diffs.toString()).isEmpty();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void sameRejectionsAndTextsAsRealHg() throws Exception {
        assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("trkerr-");
        try {
            Path repo = dir.resolve("r");
            assertThat(TestHg.run(dir, "init", repo.toString()).rc()).isZero();
            Files.writeString(repo.resolve("a.py"), "x\n");
            assertThat(TestHg.run(repo, "add", "a.py").rc()).isZero();
            StringBuilder diffs = new StringBuilder();
            for (String e : expressions()) {
                Files.writeString(repo.resolve(".hg/hgrc"),
                        "[extensions]\nlfs=\n[lfs]\nusercache=" + dir.resolve("uc") + "\ntrack=" + e + "\n", StandardCharsets.UTF_8);
                var run = TestHg.run(repo, "commit", "-m", "c", "-d", "1 0");
                String want = run.rc() == 0 ? "ok"
                        : run.out().strip().replaceFirst("^hg: ", "").split("\n\\(see", 2)[0].replace('\n', ' ');
                if (run.rc() == 0) {
                    assertThat(TestHg.run(repo, "rollback", "-f").rc()).isZero();
                }
                String got = "ok";
                try {
                    LfsTrack.compile(null, e.strip(), null); // config values arrive with surrounding whitespace already stripped
                } catch (RepoFormatException x) {
                    got = x.getMessage().replaceFirst("^parse error in lfs.track", "parse error");
                }
                if (!want.equals(got)) {
                    diffs.append(e).append(" hg=").append(want).append(" ours=").append(got).append('\n');
                }
            }
            assertThat(diffs.toString()).isEmpty();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
