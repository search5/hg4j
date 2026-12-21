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
package io.github.search5.hg4j.internal.wire;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.api.Hg;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** PERF2 29: memoization of the branchmap response (identical bytes while the repository is unchanged, recomputed once it changes). */
class BranchmapMemoTest {
    /** Commits with a large description so the changelog index leaves inline mode (the memo is not used for inline indexes). Rewriting the same file is rejected as no change, so each call touches a different file. */
    private static int seq;

    private static void grow(Path repo) throws Exception {
        seq++;
        try (Hg hg = Hg.open(repo)) {
            hg.commit().setParent(new io.github.search5.hg4j.write.ParentSpec.Node(hg.tip().call()))
                    .setUser(new io.github.search5.hg4j.HgUser("t <t@example.org>")).setMessage("x".repeat(300_000))
                    .addChange(new io.github.search5.hg4j.write.FileChange.Put("grow" + seq,
                            io.github.search5.hg4j.FileContent.of(new byte[] {(byte) seq}), null)).call();
        }
    }

    private static int hits() {
        return BranchmapMemo.hits();
    }

    @Test
    void sameBytesFromTheMemoAndRecomputedAfterTheRepositoryChanges() throws Exception {
        try (WireFixture f = WireFixture.of("W1-linear", "")) {
            grow(f.repo);
            BranchmapMemo.clear();
            String first = f.text(f.http("branchmap"));
            int h0 = hits();
            String second = f.text(f.http("branchmap"));
            assertThat(second).isEqualTo(first);
            assertThat(hits()).as("두 번째 요청은 기억에서").isEqualTo(h0 + 1);

            // Same bytes as the computation done without a memo
            BranchmapMemo.clear();
            assertThat(f.text(f.http("branchmap"))).isEqualTo(first);

            // When a commit changes the repository, the memo is not used and a fresh answer is produced
            grow(f.repo);
            int h1 = hits();
            String changed = f.text(f.http("branchmap"));
            assertThat(hits()).isEqualTo(h1);
            assertThat(changed).isNotEqualTo(first);
            BranchmapMemo.clear();
            assertThat(f.text(f.http("branchmap"))).isEqualTo(changed);
        }
    }

    @Test
    void phaserootsChangeInvalidatesTheMemo() throws Exception {
        try (WireFixture f = WireFixture.of("W1-linear", "")) {
            grow(f.repo);
            BranchmapMemo.clear();
            String before = f.text(f.http("branchmap"));
            String tip;
            try (Hg hg = Hg.open(f.repo)) {
                tip = hg.tip().call().toString();
            }
            int h0 = hits();
            // Making the tip secret removes it from the range the server exposes, so the branchmap changes
            Files.writeString(f.repo.resolve(".hg/store/phaseroots"), "2 " + tip + "\n");
            String after = f.text(f.http("branchmap"));
            assertThat(hits()).as("열쇠가 달라 기억을 쓰지 않음").isEqualTo(h0);
            assertThat(after).isNotEqualTo(before);
            BranchmapMemo.clear();
            assertThat(f.text(f.http("branchmap"))).isEqualTo(after);
        }
    }

    @Test
    void aJournalLeftBehindIsNeverMemoized() throws Exception {
        try (WireFixture f = WireFixture.of("W1-linear", "")) {
            BranchmapMemo.clear();
            f.http("branchmap");
            f.http("branchmap");
            int h0 = hits();
            Files.writeString(f.repo.resolve(".hg/store/journal"), "");
            try {
                f.http("branchmap");
            } catch (Exception expectedWhenTheJournalIsRefused) {
                // A pending-transaction marker may make the read fail; it is enough that the memo is not used to answer in that case
            }
            assertThat(hits()).isEqualTo(h0);
        }
    }
}
