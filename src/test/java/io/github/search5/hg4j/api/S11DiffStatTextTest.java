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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.query.DiffFormat;
import io.github.search5.hg4j.query.DiffOptions;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S11 DF-23 (--stat): compares the text of {@code DiffFormat.STAT} byte for byte with real hg's {@code hg diff --stat} (bar shortening, name column width, Bin, renames). */
class S11DiffStatTextTest {
    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static String hg(Path dir, String... args) throws Exception {
        String[] full = new String[args.length + 2];
        full[0] = "--encoding";
        full[1] = "utf-8";
        System.arraycopy(args, 0, full, 2, args.length);
        TestHg.Out o = TestHg.run(dir, full);
        assertThat(o.rc()).as(String.join(" ", full) + ": " + o.out()).isZero();
        return o.out();
    }

    private static void write(Path dir, String name, String text) throws Exception {
        Path p = dir.resolve(name);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text);
    }

    private static String lines(String prefix, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            sb.append(prefix).append(i).append('\n');
        }
        return sb.toString();
    }

    private static void compare(Path dir, boolean git) throws Exception {
        String a = hg(dir, "log", "-r", "0", "-T", "{node}");
        String b = hg(dir, "log", "-r", "1", "-T", "{node}");
        String expected = git ? hg(dir, "diff", "--stat", "--git", "-r", "0", "-r", "1") : hg(dir, "diff", "--stat", "-r", "0", "-r", "1");
        try (Hg h = Hg.open(dir, options())) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            h.diff().setFrom(NodeId.fromHex(a)).setTo(NodeId.fromHex(b)).setFormat(DiffFormat.STAT)
                    .setOptions(DiffOptions.builder().git(git).build()).copyTo(out);
            assertThat(out.toString(StandardCharsets.UTF_8)).isEqualTo(expected);
        }
    }

    private void scenario(String name, java.util.function.Consumer<Path> first, java.util.function.Consumer<Path> second, boolean git, String... hgSteps)
            throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("dstat");
        try {
            Path dir = work.resolve(name);
            Files.createDirectories(dir);
            hg(dir, "init", ".");
            first.accept(dir);
            hg(dir, "commit", "-A", "-m", "c0", "-u", "t", "-d", "0 0");
            second.accept(dir);
            for (String step : hgSteps) {
                hg(dir, step.split(" "));
            }
            hg(dir, "commit", "-A", "-m", "c1", "-u", "t", "-d", "0 0");
            compare(dir, git);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static void w(Path d, String n, String t) {
        try {
            write(d, n, t);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void smallMixedChange() throws Exception {
        scenario("small", d -> {
            w(d, "a.txt", lines("a", 5));
            w(d, "gone.txt", "bye\n");
            w(d, "d/keep.txt", lines("k", 3));
        }, d -> {
            w(d, "a.txt", lines("a", 5) + "more\n");
            w(d, "new.txt", lines("n", 12));
            w(d, "d/keep.txt", "k0\nchanged\nk2\n");
            try {
                Files.delete(d.resolve("gone.txt"));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, false);
    }

    @Test
    void largeCountsAreScaledIntoTheGraph() throws Exception {
        scenario("scaled", d -> {
            w(d, "big.txt", lines("old", 400));
            w(d, "tiny.txt", "x\n");
        }, d -> {
            w(d, "big.txt", lines("new", 700));
            w(d, "tiny.txt", "y\n");
            w(d, "mid.txt", lines("m", 90));
        }, false);
    }

    @Test
    void veryLongNamesShrinkTheGraphToItsMinimum() throws Exception {
        String longName = "a/very/long/directory/name/that/keeps/going/and/going/forever/and/ever/amen/file.txt";
        scenario("longname", d -> w(d, longName, lines("x", 30)), d -> {
            w(d, longName, lines("y", 80));
            w(d, "s.txt", "z\n");
        }, false);
    }

    @Test
    void wideCharactersCountTwoColumns() throws Exception {
        scenario("wide", d -> {
            w(d, "한글 이름.txt", lines("a", 4));
            w(d, "plain.txt", lines("p", 4));
        }, d -> {
            w(d, "한글 이름.txt", lines("b", 9));
            w(d, "plain.txt", lines("p", 5));
            w(d, "日本語/ファイル", "x\n");
            w(d, "emoji-😀.txt", "x\ny\n");
            w(d, "laté.txt", "x\n");
        }, false);
    }

    @Test
    void binaryFilesShowBin() throws Exception {
        scenario("binary", d -> {
            try {
                Files.write(d.resolve("data.bin"), new byte[] {0, 1, 2, 3});
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            w(d, "t.txt", "x\n");
        }, d -> {
            try {
                Files.write(d.resolve("data.bin"), new byte[] {0, 1, 2, 3, 4, 5});
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            w(d, "t.txt", "x\ny\n");
        }, false);
    }

    @Test
    void renamesAndCopiesInGitFormat() throws Exception {
        scenario("rename", d -> {
            w(d, "oldname.txt", lines("r", 8));
            w(d, "src.txt", lines("s", 3));
        }, d -> {
            w(d, "src.txt", lines("s", 3) + "added\n");
        }, true, "mv oldname.txt moved.txt", "copy src.txt copied.txt");
    }
}
