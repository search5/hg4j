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
package io.github.search5.hg4j.internal.hooks;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import vectors.Json;
import vectors.Vectors;

/** S03 8.4 hook order per operation, and H-26b: derived from the recorded reference scenes and from the spec text. */
class HookSequencesTest {
    private static final Set<String> NOT_TRANSACTION = Set.of("prelistkeys", "listkeys", "preoutgoing", "outgoing", "prewlock", "prelock");

    private static Map<String, List<String>> recorded() throws Exception {
        Map<String, List<String>> out = new java.util.HashMap<>();
        List<Map<String, Object>> all = new ArrayList<>(Vectors.jsonl("S03", "hooks.jsonl.xz"));
        all.addAll(Vectors.jsonl("S03", "hooks-lock.jsonl.xz"));
        for (Map<String, Object> sc : all) {
            List<String> seq = new ArrayList<>();
            for (Object o : Json.list(Json.map(sc.get("expect")).get("hooks"))) {
                seq.add((String) Json.map(o).get("hook"));
            }
            out.put((String) sc.get("id"), seq);
        }
        return out;
    }

    private static List<String> txnOnly(List<String> seq) {
        List<String> out = new ArrayList<>(seq);
        out.removeIf(NOT_TRANSACTION::contains);
        return out;
    }

    private static List<String> withoutLocks(List<String> seq) {
        List<String> out = new ArrayList<>(seq);
        out.removeIf(h -> h.equals("prewlock") || h.equals("prelock"));
        return out;
    }

    @Test
    void wire_push_의_순서가_기록과_같다() throws Exception {
        Map<String, List<String>> rec = recorded();
        assertThat(HookSequences.wirePush(2, 2, 2, false)).isEqualTo(txnOnly(rec.get("http-push")));
        assertThat(HookSequences.wirePush(1, 1, 1, false)).isEqualTo(txnOnly(rec.get("http-push-changesets-only")));
        assertThat(HookSequences.wirePush(0, 1, 0, false)).isEqualTo(txnOnly(rec.get("http-push-bookmark-only")));
        assertThat(HookSequences.wirePush(0, 2, 0, false)).isEqualTo(txnOnly(rec.get("http-push-bookmark-delete")));
        assertThat(HookSequences.wirePush(0, 0, 1, false)).isEqualTo(txnOnly(rec.get("http-push-phase-only")));
        assertThat(HookSequences.wirePush(0, 0, 1, false)).as("phase 만: prepushkey 와 changegroup 계열 없음")
                .doesNotContain("prepushkey", "prechangegroup", "changegroup", "incoming");
    }

    @Test
    void bundle1_push_는_changegroup_트랜잭션_뒤에_pushkey_명령이_따로_온다() throws Exception {
        assertThat(HookSequences.bundle1Push(1, 1, 1, false)).isEqualTo(txnOnly(recorded().get("http-push-bundle1")));
    }

    @Test
    void pushkey_명령의_순서가_기록과_같다_prepushkey_는_트랜잭션_밖이고_잠금_훅보다_먼저다() throws Exception {
        Map<String, List<String>> rec = recorded();
        assertThat(HookSequences.pushkeyBookmark(false)).isEqualTo(txnOnly(rec.get("http-pushkey-bookmark")));
        assertThat(HookSequences.pushkeyPhase(1, false)).isEqualTo(txnOnly(rec.get("http-pushkey-phase")));
        assertThat(HookSequences.pushkeyPhase(1, true)).isEqualTo(
                List.of("prepushkey", "prewlock", "prelock", "pretxnopen", "pretxnclose-phase", "pretxnclose", "txnclose-phase", "txnclose", "pushkey"));
        assertThat(HookSequences.pushkeyNoChange(false))
                .containsExactly("prepushkey", "pretxnopen", "pretxnclose", "txnclose", "pushkey");
    }

    @Test
    void 라이브러리의_unbundle_pull_bookmark_phase_순서가_기록과_같다() throws Exception {
        Map<String, List<String>> rec = recorded();
        assertThat(HookSequences.libraryUnbundle(2, 2, false)).isEqualTo(txnOnly(rec.get("local-unbundle")));
        assertThat(HookSequences.libraryPull(2, 2, 2, false)).isEqualTo(txnOnly(rec.get("local-pull")));
        assertThat(HookSequences.libraryPull(2, 2, 2, false)).doesNotContain("pushkey");
        assertThat(HookSequences.bookmarkCommand(false)).isEqualTo(txnOnly(rec.get("local-bookmark-new")));
        assertThat(HookSequences.phaseCommand(1, false)).isEqualTo(txnOnly(rec.get("local-phase-secret")));
    }

    @Test
    void 당겨_가기와_stream_clone_의_서버_쪽_순서() throws Exception {
        Map<String, List<String>> rec = recorded();
        assertThat(HookSequences.wirePull(true)).isEqualTo(List.of("preoutgoing", "prelistkeys", "listkeys", "outgoing"));
        assertThat(HookSequences.wirePull(false)).isEqualTo(List.of("prelistkeys", "listkeys"));
        assertThat(HookSequences.streamClone()).as("H-27: prelock 만, preoutgoing 과 outgoing 없음")
                .isEqualTo(List.of("prelock", "prelistkeys", "listkeys"));
        assertThat(rec.get("lock-http-clone-stream")).isEqualTo(HookSequences.streamClone());
    }

    @Test
    void H26_쓰기_트랜잭션은_잠금_훅_둘이_pretxnopen_앞에_온다() {
        for (List<String> s : List.of(HookSequences.wirePush(1, 1, 1, true), HookSequences.libraryUnbundle(1, 1, true),
                HookSequences.libraryPull(1, 1, 1, true), HookSequences.bookmarkCommand(true),
                HookSequences.bundle1Push(1, 1, 1, true))) {
            int open = s.indexOf("pretxnopen");
            assertThat(s.indexOf("prewlock")).isLessThan(s.indexOf("prelock"));
            assertThat(s.indexOf("prelock")).isLessThan(open);
            assertThat(Collections.frequency(s, "prewlock")).isEqualTo(Collections.frequency(s, "prelock"));
        }
        assertThat(HookSequences.wirePush(1, 1, 1, true).subList(0, 3)).containsExactly("prewlock", "prelock", "pretxnopen");
    }

    @Test
    void H26c_로컬_phase_명령은_prelock_만_부른다() {
        assertThat(HookSequences.phaseCommand(2, true)).containsExactly("prelock", "pretxnopen", "pretxnclose-phase",
                "pretxnclose-phase", "pretxnclose", "txnclose-phase", "txnclose-phase", "txnclose");
        assertThat(HookSequences.phaseCommand(0, true)).containsExactly("prelock", "pretxnopen", "pretxnclose", "txnclose");
        assertThat(HookSequences.phaseCommand(1, false)).doesNotContain("prelock", "prewlock");
    }

    @Test
    void H26b_커밋은_잠금_훅이_precommit_앞이고_거절하는_precommit_에서도_이미_돈_것이다() {
        List<String> commit = HookSequences.commit(0, 1);
        assertThat(commit).containsExactly("prewlock", "prelock", "precommit", "pretxnopen", "pretxncommit", "pretxnclose-phase",
                "pretxnclose", "txnclose-phase", "txnclose", "commit");
        assertThat(HookSequences.commit(0, 0)).containsExactly("prewlock", "prelock", "precommit", "pretxnopen", "pretxncommit",
                "pretxnclose", "txnclose", "commit");
        assertThat(commit.indexOf("prelock")).isLessThan(commit.indexOf("precommit"));
    }

    @Test
    void H26b_태그는_pretag_뒤에_커밋_순서이고_tag_는_pretxnclose_다음_txnclose_앞() {
        assertThat(HookSequences.tag(0, 0)).containsExactly("prewlock", "prelock", "pretag", "precommit", "pretxnopen",
                "pretxncommit", "pretxnclose", "tag", "txnclose", "commit");
    }

    @Test
    void H26b_메모리_병합_graft_squash_는_precommit_과_commit_이_없다() {
        assertThat(HookSequences.memoryMerge(0, 0)).containsExactly("prewlock", "prelock", "pretxnopen", "pretxncommit",
                "pretxnclose", "txnclose");
        assertThat(HookSequences.memoryMerge(1, 1)).containsExactly("prewlock", "prelock", "pretxnopen", "pretxncommit",
                "pretxnclose-bookmark", "pretxnclose-phase", "pretxnclose", "txnclose-bookmark", "txnclose-phase", "txnclose")
                .doesNotContain("precommit", "commit");
    }

    @Test
    void 정답_lock_장면의_트랜잭션_안_부가_호출을_뺀_순서도_잠금_없는_순서와_같다() throws Exception {
        Map<String, List<String>> rec = recorded();
        assertThat(txnOnly(withoutLocks(rec.get("lock-http-push")))).isEqualTo(HookSequences.wirePush(2, 2, 2, false));
        assertThat(txnOnly(rec.get("lock-local-unbundle"))).isEqualTo(HookSequences.libraryUnbundle(2, 2, false));
    }
}
