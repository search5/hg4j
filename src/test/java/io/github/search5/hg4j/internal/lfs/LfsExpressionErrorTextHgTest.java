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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S09 L-18a, L-19, S16 M-6f: error messages for expressions in {@code .hglfs}. The key phrase that the real hg (a black box) puts in its message is also included in this library's message. */
class LfsExpressionErrorTextHgTest {
    private static byte[] latin1(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    @Test
    void hglfsErrorTextsCarryTheSameKeyPhraseAsHg() throws Exception {
        assumeTrue(TestHg.available());
        String[][] cases = {
            {"%include a.py\n[track]\n**.py = all()\n", "%include a.py"},
            {"[track]\n**.py = $\n", "syntax error"},
            {"[track]\n**.py = size(\"\\x7\")\n", "invalid \\x escape"},
            {"[track]\n**.a{b = all()\n", "reserved character: {"},
            {"[track]\n**.py = R\"a\"\n", "invalid token"},
            {"[track]\n**.py = bogus() x\n", "invalid token"},
            {"[track]\n**.py = size(R\"5\")\n", "unexpected token: string"},
            {"[track]\n**.py = (all() all())\n", "unexpected token: symbol"},
            {"[track]\n**.py = all() not all()\n", "not an infix: not"},
            {"[track]\n**.py = all() !all()\n", "not an infix: !"},
            {"[track]\n**.py = all() (all())\n", "not a symbol"},
            {"[track]\n**.py = \"**a\" (all())\n", "not a symbol"},
            {"[track]\n**.py = all() ()\n", "not a symbol"},
            {"[track]\n**.py = all() : all()\n", "not a symbol"},
            {"[track]\n**.py = all() (\n", "not a prefix: end"},
            // A parenthesis following a bare word
            {"[track]\n**.py = **a (all())\n", "unknown identifier: **a"},
            {"[track]\n**.py = a (b)\n", "unknown identifier: a"},
            {"[track]\n**.py = ** (x)\n", "unknown identifier: **"},
            {"[track]\n**.py = (a) (b)\n", "not a symbol"},
            {"[track]\n**.py = a:b(c)\n", "invalid file pattern"},
            {"[track]\n**.py = a(b) x\n", "invalid token"},
        };
        Path w = SafeFiles.newTempDir("lfserr-");
        try {
            int n = 0;
            for (String[] c : cases) {
                Path repo = w.resolve("r" + n++);
                assertThat(TestHg.run(w, "init", repo.toString()).rc()).isZero();
                Files.writeString(repo.resolve("a.py"), "x\n");
                Files.write(repo.resolve(".hglfs"), latin1(c[0]));
                TestHg.Out hg = TestHg.run(repo, "--config", "extensions.lfs=", "commit", "-Aqm", "c");
                assertThat(hg.rc()).as(c[0]).isNotZero();
                assertThat(hg.out()).as(c[0]).contains(c[1]);
                assertThatThrownBy(() -> LfsTrack.compile(latin1(c[0]), null, null)).as(c[0]).isInstanceOf(RepoFormatException.class)
                        .hasMessageContaining(c[1]);
            }
        } finally {
            SafeFiles.deleteTree(w);
        }
    }

    /** In {@code "**.\0y"} the octal escape is read as a single NUL byte. */
    @Test
    void anOctalZeroInAQuotedPatternIsTheNulByte() throws Exception {
        LfsTrack v = LfsTrack.compile(null, "\"**.\\0y\"", null);
        assertThat(v.isLfs(latin1("a.\u0000y"), 1)).isTrue();
        assertThat(v.isLfs(latin1("a.0y"), 1)).isFalse();
    }
}
