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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.store.RepoLayout;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S02 A-24, A-40 / R3-09: shapes of {@code journal} lines. Observed with real hg 7.2 (both the standard and the Rust implementation):
 * the length column is read as a Python integer, so leading zeros ({@code 00064}), surrounding whitespace, a leading {@code +} and underscores between digits are accepted. When the same file
 * appears on two lines, the <b>later line</b> wins (this differs from the "first one" in spec A-24: a correction candidate). For a non-number, a missing NUL, three or more NULs, or an empty line,
 * hg skips only that line with "couldn't read journal entry", rolls back the rest and deletes the journal (the skipped line's file stays as it is), whereas this library
 * changes nothing, rejects with {@code CORRUPT} and keeps the journal (stricter than the original: it avoids a half-done rollback with the journal gone). A negative length, 2 to the 63rd power
 * or more, and a length longer than the file make hg abort and keep the journal as well. For a {@code ..} path hg would truncate a file outside the store as is, but we
 * reject it.
 */
class JournalLineRulesTest {
    private Path root;
    private Path store;

    @BeforeEach
    void setUp() throws IOException {
        root = SafeFiles.newTempDir("jl");
        store = root.resolve(".hg/store");
        Files.createDirectories(store.resolve("data"));
        Files.writeString(root.resolve(".hg/requires"), "dotencode\nfncache\ngeneraldelta\nrevlogv1\nstore\n");
        Files.writeString(store.resolve("requires"), "");
        Files.write(store.resolve("data/a.i"), "0123456789".repeat(14).getBytes(StandardCharsets.ISO_8859_1)); // 140 bytes
    }

    @AfterEach
    void tearDown() throws IOException {
        SafeFiles.deleteTree(root);
    }

    private long recoverWith(String journal) throws IOException {
        Files.write(store.resolve("journal"), journal.getBytes(StandardCharsets.ISO_8859_1));
        Recovery.recover(RepoLayout.open(root), 0);
        return Files.size(store.resolve("data/a.i"));
    }

    @Test
    void sameFileTwiceTheLastLineWinsLikeHg() throws IOException {
        assertThat(recoverWith("data/a.i\u000050\ndata/a.i\u00001\n")).isEqualTo(1);
    }

    @Test
    void sameFileTwiceTheLastLineWinsEvenWhenItIsLonger() throws IOException {
        assertThat(recoverWith("data/a.i\u00001\ndata/a.i\u000050\n")).isEqualTo(50);
    }

    @Test
    void lengthsSpelledLikePythonIntegersAreRead() throws IOException {
        for (String len : new String[] {"00064", " 64", "64 ", "+64", "6_4"}) {
            Files.write(store.resolve("data/a.i"), new byte[140]);
            assertThat(recoverWith("data/a.i\u0000" + len + "\n")).as("[%s]".formatted(len)).isEqualTo(64);
        }
    }

    @Test
    void malformedLinesAreRefusedAndTheJournalAndFilesStayWhereHgSkipsThem() throws IOException {
        for (String bad : new String[] {"data/a.i\u0000abc\n", "data/a.i 64\n", "data/a.i\u00001\u0000x\n", "\n", "data/a.i\u00001e1\n"}) {
            Files.writeString(store.resolve("journal"), "data/a.i\u000050\n" + bad, StandardCharsets.ISO_8859_1);
            assertThatThrownBy(() -> Recovery.recover(RepoLayout.open(root), 0)).as(bad).isInstanceOfSatisfying(TxnException.class,
                    e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CORRUPT));
            assertThat(store.resolve("journal")).as("journal 을 남긴다: %s".formatted(bad)).exists();
            assertThat(Files.size(store.resolve("data/a.i"))).as("아무것도 바꾸지 않는다").isEqualTo(140);
        }
    }

    @Test
    void negativeHugeLongerAndEscapingLinesAreRefusedLikeHgAbortsAndJournalStays() throws IOException {
        for (String bad : new String[] {"data/a.i\u0000-1\n", "data/a.i\u00009223372036854775808\n", "data/a.i\u0000141\n",
            "../x\u00001\n", "/etc/x\u00001\n"}) {
            Files.writeString(store.resolve("journal"), bad, StandardCharsets.ISO_8859_1);
            assertThatThrownBy(() -> Recovery.recover(RepoLayout.open(root), 0)).as(bad).isInstanceOf(TxnException.class);
            assertThat(store.resolve("journal")).as(bad).exists();
            assertThat(Files.size(store.resolve("data/a.i"))).isEqualTo(140);
        }
    }

    @Test
    void realHgReadsTheSameShapesTheSameWay() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(TestHg.available());
        Path repo = root.resolveSibling(root.getFileName() + "-hg");
        assertThat(TestHg.run(root.getParent(), "init", repo.toString()).rc()).isZero();
        try {
            Files.writeString(repo.resolve("a"), "a\n");
            assertThat(TestHg.run(repo, "add", "-q").rc()).isZero();
            assertThat(TestHg.run(repo, "commit", "-q", "-m", "a").rc()).isZero();
            Path idx = repo.resolve(".hg/store/data/a.i");
            long full = Files.size(idx);
            String[][] cases = {{"data/a.i\u000050\ndata/a.i\u00001\n", "1"}, {"data/a.i\u0000 1\n", "1"}, {"data/a.i\u000000001\n", "1"}};
            for (String[] c : cases) {
                byte[] orig = Files.readAllBytes(idx);
                Files.writeString(repo.resolve(".hg/store/journal"), c[0], StandardCharsets.ISO_8859_1);
                // 50 on the first line is shorter than the file (about 64), so it is a rollback, and the last line wins
                assertThat(TestHg.run(repo, "recover").rc()).isZero();
                assertThat(Files.size(idx)).isEqualTo(Long.parseLong(c[1]));
                Files.write(idx, orig);
                assertThat(Files.size(idx)).isEqualTo(full);
            }
        } finally {
            SafeFiles.deleteTree(repo);
        }
    }
}
