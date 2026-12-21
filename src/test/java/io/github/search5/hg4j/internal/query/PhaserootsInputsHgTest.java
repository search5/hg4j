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
package io.github.search5.hg4j.internal.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.HgEnvironment;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * R3-26 (S10 B-1 to B-6): when the number and node shape of a {@code phaseroots} line are abnormal (leading space, a sign, leading
 * zeros, the same node twice, upper case, no trailing newline, CRLF, a tab, and phases 32 and 96 in a repository without the
 * matching requirement), the visible revisions and their effective phases match a real hg 7.2. Only revision 2 is examined.
 * Requires a real {@code hg}.
 */
@Tag("serial")
class PhaserootsInputsHgTest {
    private static final String HG = "/usr/bin/hg";
    private Path root;
    private Path repo;
    private String n2;

    private String hg(String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("bash", "-c", "ulimit -v 4000000; exec \"$@\"", "x", HG));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(repo.toFile()).redirectErrorStream(false);
        pb.environment().put("HGPLAIN", "1");
        pb.environment().put("HGUSER", "t <t@x>");
        pb.environment().put("HGRCPATH", "");
        pb.environment().put("LC_ALL", "C.UTF-8");
        Process p = pb.start();
        byte[] out = p.getInputStream().readAllBytes();
        p.getErrorStream().readAllBytes();
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return p.exitValue() == 0 ? new String(out, StandardCharsets.UTF_8).trim() : "ERROR";
    }

    @BeforeEach
    void setUp() throws Exception {
        assumeThat(Files.isExecutable(Path.of(HG))).isTrue();
        root = SafeFiles.newTempDir("pin");
        repo = root.resolve("r");
        Files.createDirectories(repo);
        hg("init");
        for (int i = 0; i < 3; i++) {
            Files.writeString(repo.resolve("f" + i), i + "\n");
            hg("add", "f" + i);
            hg("commit", "-m", "c" + i);
        }
        n2 = hg("log", "-r", "2", "-T", "{node}");
    }

    @AfterEach
    void tearDown() throws Exception {
        SafeFiles.deleteTree(root);
    }

    /** The visible revisions as a {@code rev:phase} list, highest revision first, in the same text shape hg prints. */
    private String ours() throws Exception {
        RepoState st = RepoState.of(OpenRepo.open(repo, HgEnvironment.builder().build()));
        List<Integer> revs = new ArrayList<>();
        for (int r : st.visibleRevs(io.github.search5.hg4j.HgScope.INCLUDING_SECRET)) {
            revs.add(r);
        }
        StringBuilder sb = new StringBuilder();
        for (int i = revs.size() - 1; i >= 0; i--) {
            int r = revs.get(i);
            int p = st.phases()[r];
            sb.append(sb.length() == 0 ? "" : " ").append(r).append(':').append(p == 0 ? "public" : p == 1 ? "draft" : p == 2 ? "secret" : p == 32 ? "archived" : "internal");
        }
        return sb.toString();
    }

    private void same(String what) throws Exception {
        assertThat(ours()).as(what).isEqualTo(hg("log", "-T", "{rev}:{phase} "));
    }

    @Test
    void phaserootsLinesTheRealHgAccepts() throws Exception {
        Path file = repo.resolve(".hg/store/phaseroots");
        String[] lines = {"2 " + n2 + "\n", "2 " + n2 + "\n1 " + n2 + "\n", "+2 " + n2 + "\n", " 2   " + n2 + "\n", "02 " + n2 + "\n",
            "2 " + n2 + "\n2 " + n2 + "\n", "2 " + n2.toUpperCase() + "\n", "2 " + n2, "2 " + n2 + "\r\n", "2\t" + n2 + "\n", "0 " + n2 + "\n",
            "00 " + n2 + "\n", "+0 " + n2 + "\n", "1 " + n2 + "\n", "001 " + n2 + "\n", "96 " + n2 + "\n", "32 " + n2 + "\n",
            "2 1111111111111111111111111111111111111111\n"};
        for (String l : lines) {
            Files.writeString(file, l, StandardCharsets.UTF_8);
            same("phaseroots " + l.replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t"));
        }
    }

    @Test
    void linesTheRealHgCrashesOnAreACleanCorruptErrorHere() throws Exception {
        // hg 7.2 dies with a Python traceback on an empty line, a number alone, a node alone, a trailing extra word, a malformed node and an unknown phase number (3). Here each one is a clean CORRUPT error
        Path file = repo.resolve(".hg/store/phaseroots");
        for (String l : new String[] {"\n2 " + n2 + "\n", "2 " + n2 + "\n\n", "2\n", n2 + "\n", "2 " + n2 + " extra\n", "2 zz\n",
            "2 " + n2.substring(0, 38) + "\n", "x " + n2 + "\n", "3 " + n2 + "\n"}) {
            Files.writeString(file, l, StandardCharsets.UTF_8);
            assertThat(hg("log", "-T", "{rev} ")).as("hg: " + l).isEqualTo("ERROR");
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> ours()).as("ours: " + l)
                    .isInstanceOfSatisfying(io.github.search5.hg4j.internal.error.RepoFormatException.class,
                            e -> assertThat(e.kind()).isEqualTo(io.github.search5.hg4j.errors.HgErrorKind.CORRUPT));
        }
    }
}
