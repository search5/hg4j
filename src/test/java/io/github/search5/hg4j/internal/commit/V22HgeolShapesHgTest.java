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
package io.github.search5.hg4j.internal.commit;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.spi.ContentFilters;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * V22 (R3-30): for many shapes of {@code .hgeol} (missing section, unknown style name, {@code native} value, syntax errors, binary
 * content, lower-case style), the built-in end-of-line conversion must store the same text as the real hg {@code commit} run with
 * the {@code eol} extension enabled. When hg rejects the file, this library's commit must fail too. Skipped without hg.
 */
class V22HgeolShapesHgTest {
    private static final HgUser USER = new HgUser("t");
    private static final OffsetDateTime EPOCH = OffsetDateTime.of(1970, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static final List<String> CASES = List.of(
            "[patterns]\n**.txt = LF\n", "[patterns]\n**.txt = CRLF\n", "[patterns]\n**.txt = FOO\n", "[patterns]\n**.txt = BIN\n",
            "**.txt = LF\n", "[patterns]\n**.txt LF\n", "[repository]\nnative = CRLF\n[patterns]\n**.txt = native\n",
            "[repository]\nnative = BAD\n[patterns]\n**.txt = native\n", "[patterns]\n**.txt = native\n", "[repository\n**.txt = LF\n",
            "\0\1\2binary\n", "[patterns]\n** = LF\n", "[patterns]\n**.dat = LF\n", "[patterns]\n**.txt = lf\n",
            "[patterns]\n**.txt = LF\n**.txt = CRLF\n", "[patterns]\n# note\n; also\n**.txt = LF\n", "[patterns]\r\n**.txt = LF\r\n",
            "[patterns]\n**.txt=LF\n", "[patterns]\n  **.txt  =  LF  \n", "[patterns]\n**.txt = LF\n[other]\nx = y\n");

    @Test
    void hgeol_모양마다_실제_hg_가_저장한_글과_같다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("v22eol");
        try {
            int n = 0;
            for (String hgeol : CASES) {
                String label = "[" + hgeol.replace("\n", "\\n").replace("\r", "\\r").replace("\0", "\\0") + "] ";
                Path viaHg = work.resolve("h" + n);
                Path viaLib = work.resolve("l" + n++);
                Files.createDirectories(viaHg);
                TestHg.run(viaHg, "init", ".");
                Files.writeString(viaHg.resolve(".hg/hgrc"), "[extensions]\neol =\n");
                Files.write(viaHg.resolve(".hgeol"), hgeol.getBytes(StandardCharsets.ISO_8859_1));
                Files.write(viaHg.resolve("f.txt"), "a\r\nb\r\n".getBytes(StandardCharsets.ISO_8859_1));
                Files.write(viaHg.resolve("g.txt"), "c\nd\n".getBytes(StandardCharsets.ISO_8859_1));
                Files.write(viaHg.resolve("bin.dat"), "a\0b\r\n".getBytes(StandardCharsets.ISO_8859_1));
                TestHg.run(viaHg, "add", "-q", ".hgeol", "f.txt", "g.txt", "bin.dat");
                TestHg.Out c = TestHg.run(viaHg, "commit", "-m", "x", "-u", "t", "-d", "0 0");

                Hg.init().setDirectory(viaLib).setOptions(options()).call().close();
                try (Hg hg = Hg.open(viaLib, options())) {
                    var cmd = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("x").setDate(EPOCH)
                            .setContentFilters(ContentFilters.builder().builtinEol(true).build())
                            .addChange(new FileChange.Put(".hgeol", FileContent.of(hgeol.getBytes(StandardCharsets.ISO_8859_1)), null))
                            .addChange(new FileChange.Put("f.txt", FileContent.of("a\r\nb\r\n".getBytes(StandardCharsets.ISO_8859_1)), null))
                            .addChange(new FileChange.Put("g.txt", FileContent.of("c\nd\n".getBytes(StandardCharsets.ISO_8859_1)), null))
                            .addChange(new FileChange.Put("bin.dat", FileContent.of("a\0b\r\n".getBytes(StandardCharsets.ISO_8859_1)), null));
                    if (c.rc() != 0) {
                        org.assertj.core.api.Assertions.assertThatThrownBy(cmd::call).as(label + "hg: " + c.out()).isNotNull();
                        continue;
                    }
                    cmd.call();
                }
                for (String f : new String[] {"f.txt", "g.txt", "bin.dat", ".hgeol"}) {
                    byte[] expected = TestHg.runBinary("/usr/bin/hg", viaHg, "cat", "-r", "0", f).out();
                    byte[] actual = TestHg.runBinary("/usr/bin/hg", viaLib, "cat", "-r", "0", f).out();
                    assertThat(new String(actual, StandardCharsets.ISO_8859_1)).as(label + f).isEqualTo(new String(expected, StandardCharsets.ISO_8859_1));
                }
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
