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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.internal.TestHg;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** Compares the error texts for bad predicate arguments and operator positions in fileset expressions with those of the real hg 7.2 {@code hg files 'set:...'}. Skipped without hg. */
class FilesetErrorTextHgTest {
    private static final String[] EXPRESSIONS = {
        "size(a-b)", "size(not x)", "size(a, b)", "size(f())", "size()", "size(x:1)", "size(re:1)", "size(path:1)", "size(-1)",
        "eol(a-b)", "eol(a,b)", "eol(binary())", "eol(re:dos)", "eol(glob:dos)", "eol(zz:dos)", "eol(set:dos)", "eol(!x)",
        "encoding(a-b)", "encoding(re:ascii)", "grep(a, b)", "grep(re:x)", "grep(x:y)", "grep(f())",
        "revs(a-b, a)", "revs(re:0, a)", "revs(f(), a)", "status(a-b, 0, a)", "status(0, a-b, a)", "status(re:0, 0, a)",
        "subrepo(a-b)", "subrepo(not a)", "subrepo(x:y)", "subrepo(a, b)", "zz:a", "zz:a and size('q')",
        "binary() not binary()", "binary() !binary()", "a not", "(a not b)", "binary() (binary())", "(a) (b)", "'a' (b)", "(a):b",
        "a:b:c", "(a) (b", "(a) (b) )", "(a) :", "binary() binary()", "(a b)", "(a \"b\")", "binary((a) b)", "(a", "(a:b c)",
        "path:(a)", "path:((a))", "path:((a)", "path:()", "zz:(a)", "path:(a b)", "-", "(-)", "- a", "a or -",
        // Positions of syntax errors (byte offsets; for quoted strings, the start of the content)
        "all() all()", "(all() all())", "(all()", "all())", "all() not", "all() and", "and all()", "()", "  ()", "!", "-", " -", " - a",
        "all() ||", "\"abc", " r\"abc", "all() ,", ",", "$", "all() $", "size(", "size(1", "size(1 2)", "all( )x", "a b", "all() - ",
        "(a)(", "x:(", "a !b", "a \"bb\"", "(a \"bb\")", "\u00e9 \u00e9", "\u00e9 $", ")", "a)", "( a"
    };

    private static final Pattern HG_ERROR = Pattern.compile("(parse error(?: at \\d+)?: [^\\n]*)");

    @Test
    void errorTextsMatchRealHg() throws Exception {
        assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("fserr-");
        try {
            Path repo = dir.resolve("r");
            assertThat(TestHg.run(dir, "init", repo.toString()).rc()).isZero();
            Files.writeString(repo.resolve("a"), "x\n");
            assertThat(TestHg.run(repo, "ci", "-qAm", "c", "-d", "1 0").rc()).isZero();
            StringBuilder diffs = new StringBuilder();
            for (String e : EXPRESSIONS) {
                Matcher m = HG_ERROR.matcher(TestHg.run(repo, "files", "-r", "0", "set:" + e).out());
                String want = m.find() ? m.group(1).strip() : "no error";
                String got = "no error";
                try {
                    Filesets.matcher(e, FixtureRevision.EMPTY, null);
                } catch (HgInputException x) {
                    got = x.getMessage().replaceFirst("^.*?(?=parse error)", "");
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

    /** Errors in expressions nested inside {@code revs} and {@code status} are reported only after the revisions are resolved. This compares the order of errors that appear only once the expression is evaluated. */
    @Test
    void errorOrderOfNestedExpressionsMatchesRealHg() throws Exception {
        assumeTrue(TestHg.available());
        String[] expressions = {
            "revs('', x)", "revs('', **)", "status('', 0, a)", "status(0, '', a)", "revs(zz, a:b(c))", "revs(zz, nosuch())",
            "status(zz, 0, nosuch())", "status(0, zz, size(x))", "status(0, 0, size(x))", "revs(0, size(x))", "revs(zz, size(x))",
            "revs(0, a:b(c))", "a:b(c)", "a:b()", "revs(0, nosuch())", "revs(0, zz:a)", "revs(zz, zz:a)", "nosuch() and revs(zz, a)",
            "revs(zz, a) and nosuch()", "status(zz, 0, a) or size(x)", "revs(0, revs(zz, nosuch()))", "revs(0, (a, b))",
            "revs(zz, (a, b))",
            "status('', 0, a) or size(x)", "status(zz, '', a)", "status(0, '', nosuch())", "revs('', a) or size(x)"
        };
        Path dir = SafeFiles.newTempDir("fsorder-");
        try {
            Path repo = dir.resolve("r");
            assertThat(TestHg.run(dir, "init", repo.toString()).rc()).isZero();
            Files.writeString(repo.resolve("a"), "x\n");
            assertThat(TestHg.run(repo, "ci", "-qAm", "c", "-d", "1 0").rc()).isZero();
            java.util.Map<String, FixtureRevision.Entry> files = new java.util.LinkedHashMap<>();
            files.put("a", new FixtureRevision.Entry("", new byte[] {'x', '\n'}));
            java.util.Map<String, FixtureRevision> names = new java.util.HashMap<>();
            FixtureRevision r0 = new FixtureRevision(files, java.util.Map.of(), FixtureRevision.EMPTY, names);
            names.put("0", r0);
            StringBuilder diffs = new StringBuilder();
            for (String e : expressions) {
                String out = TestHg.run(repo, "files", "-r", "0", "set:" + e).out();
                Matcher m = HG_ERROR.matcher(out);
                String want = m.find() ? m.group(1).strip() : out.contains("unknown revision") ? "unknown revision" : "no error";
                String got = "no error";
                try {
                    Filesets.matcher(e, r0, null).matches(new byte[] {'a'});
                } catch (RuntimeException x) {
                    String text = String.valueOf(x.getMessage());
                    got = text.contains("parse error") ? text.replaceFirst("^.*?(?=parse error)", "") : "unknown revision";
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
