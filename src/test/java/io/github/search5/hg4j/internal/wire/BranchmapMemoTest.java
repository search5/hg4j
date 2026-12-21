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

/** PERF2 29번: branchmap 응답 기억(저장소가 안 바뀌면 같은 바이트, 바뀌면 다시 계산). */
class BranchmapMemoTest {
    /** 큰 설명으로 commit 해 changelog 색인이 inline 을 벗어나게 한다(기억은 inline 색인에는 쓰지 않는다. 같은 파일을 다시 쓰면 변화 없음으로 거절되므로 번호마다 다른 파일을 쓴다). */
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

            // 기억이 없을 때의 계산과 바이트가 같다
            BranchmapMemo.clear();
            assertThat(f.text(f.http("branchmap"))).isEqualTo(first);

            // commit 으로 저장소가 바뀌면 기억을 쓰지 않고 새 답을 낸다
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
            // tip 을 secret 으로 만들면 서버가 보여 주는 범위에서 빠져 branchmap 이 달라진다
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
                // 끝나지 않은 트랜잭션 표시가 있으면 읽기가 거절될 수 있다: 이때도 기억으로 답하지 않으면 된다
            }
            assertThat(hits()).isEqualTo(h0);
        }
    }
}
