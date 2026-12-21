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

import io.github.search5.hg4j.internal.TestHg;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** A pattern file with a BOM, an empty {@code syntax:} line or CR line endings behaves like real hg 7.2 does for {@code files -I include:}. Needs a real hg. */
class PatternFileEdgesHgTest {
    private static final List<String> FILES = List.of("a.txt", "b.py", "d/c.txt", "e");

    @Test
    void byteOrderMarkEmptySyntaxAndCarriageReturnBehaveLikeHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("patedge");
        try {
            Path repo = work.resolve("r");
            assertThat(TestHg.run(work, "init", repo.toString()).rc()).isZero();
            Files.createDirectory(repo.resolve("d"));
            for (String f : FILES) {
                Files.writeString(repo.resolve(f), "x\n");
            }
            assertThat(TestHg.run(repo, "ci", "-qAm", "c", "-u", "t", "-d", "0 0").rc()).isZero();
            String bom = "\u00ef\u00bb\u00bf";
            List<String> contents = List.of(bom + "a.txt\n", bom + "syntax: glob\n.*py\n", "\n" + bom + "a.txt\n",
                    "syntax: glob\nsyntax:\n*.txt\n", "syntax:\ntxt\n", "syntax: re\nsyntax:   \n\\.py$\n", "a.txt\r\nb.py\r",
                    "glob:a.txt\rb.py\n", "syntax:glob\r\n*.py\r\n");
            List<String> diffs = new ArrayList<>();
            for (String c : contents) {
                Files.write(repo.resolve("p"), c.getBytes(StandardCharsets.ISO_8859_1));
                var r = TestHg.run(repo, "files", "-I", "include:p");
                List<String> hg = r.out().lines().filter(FILES::contains).toList();
                FileMatcher m = FilePatterns.includeExclude(repo, List.of("include:p"), List.of(), null);
                List<String> ours = FILES.stream().filter(f -> m.matches(f.getBytes(StandardCharsets.UTF_8))).toList();
                if (!hg.equals(ours)) {
                    diffs.add(c.replace("\r", "\\r").replace("\n", "\\n") + " hg=" + hg + " ours=" + ours);
                }
            }
            assertThat(diffs).isEmpty();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
