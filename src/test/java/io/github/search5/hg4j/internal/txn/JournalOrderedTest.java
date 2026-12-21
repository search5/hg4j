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
package io.github.search5.hg4j.internal.txn;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.api.Hg;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * The temporary file {@code journal.ordered} that lists {@code journal} at close time (section 6606; S02 A-83): if the process dies in a call that writes or changes it,
 * both hg and the library {@code recover} return to the pre-operation state, and a leftover file (even one owned by another user and unwritable) does not block the next write.
 */
class JournalOrderedTest {
    private Path root;
    private Path repo;

    @BeforeEach
    void setUp() throws Exception {
        assumeThat(ProcSupport.hgAvailable()).isTrue();
        root = SafeFiles.newTempDir("jo");
        repo = root.resolve("repo");
        Files.createDirectories(repo);
        ProcSupport.Out o = ProcSupport.run(ProcSupport.env(new ProcessBuilder("bash", "-c",
                "set -e; hg init .; echo a>a; hg add a; hg commit -m one"), repo), 60);
        assertThat(o.rc()).as(o.out()).isZero();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (root != null) {
            SafeFiles.deleteTree(root);
        }
    }

    @Test
    void aLeftOverThatCannotBeWrittenDoesNotStopTheNextTransaction() throws Exception {
        Path left = repo.resolve(".hg/store/journal.ordered");
        Files.writeString(left, "dead");
        Files.setPosixFilePermissions(left, PosixFilePermissions.fromString("r--r--r--"));
        assumeThat(Files.isWritable(left)).isFalse();
        ProcSupport.reorderedCommit(repo);
        assertThat(left).doesNotExist();
        assertThat(Files.readString(repo.resolve(".hg/store/undo"), StandardCharsets.ISO_8859_1))
                .startsWith("data/n.i\0");
    }

    @Test
    void killedWhileReorderingTheJournalRecoversToTheStateBefore() throws Exception {
        assumeThat(ProcSupport.straceAvailable()).isTrue();
        Map<String, byte[]> before = ProcSupport.files(repo);
        int journals = 0;
        for (int k = 1; k <= 2; k++) { // 1: writing the temporary file, 2: renaming it
            Path r = root.resolve("k" + k);
            ProcSupport.copyTree(repo, r);
            Path temp = r.toRealPath().resolve(".hg/store/journal.ordered");
            List<String> cmd = new ArrayList<>(List.of("strace", "-f", "-qq", "-o", root.resolve("k.log").toString(), "-P",
                    temp.toString(), "-e", "trace=write,rename", "-e", "inject=write,rename:signal=KILL:when=" + 1));
            if (k == 2) {
                cmd.set(cmd.size() - 3, "trace=rename");
                cmd.set(cmd.size() - 1, "inject=rename:signal=KILL:when=1");
            }
            cmd.addAll(ProcSupport.javaCommand(ProcSupport.Child.class, "reorder", r.toString()));
            ProcSupport.Out o = ProcSupport.run(ProcSupport.env(new ProcessBuilder(cmd), r), 120);
            assertThat(o.rc()).as(k + " " + o.out()).isEqualTo(137);
            assertThat(r.resolve(".hg/store/journal")).as("지점 " + k).exists();
            journals++;
            Path byHg = root.resolve("hg" + k);
            ProcSupport.copyTree(r, byHg);
            ProcSupport.Out h = ProcSupport.hg(byHg, "recover");
            assertThat(h.rc()).as(h.out()).isZero();
            try (Hg hg = Hg.open(r, ProcSupport.options())) {
                hg.recover().call();
            }
            for (Path x : List.of(byHg, r)) {
                Map<String, byte[]> after = ProcSupport.files(x);
                after.remove("store/journal.ordered"); // a leftover temporary file is allowed (A-46)
                assertThat(ProcSupport.diff(before, after)).as(x.toString()).isNull();
                assertThat(ProcSupport.hg(x, "verify", "-q").out()).isBlank();
            }
            ProcSupport.reorderedCommit(r);
        }
        assertThat(journals).isEqualTo(2);
    }
}
