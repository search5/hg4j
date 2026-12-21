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
package io.github.search5.hg4j.internal.merge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.query.OpenRepo;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** S13 X-5: 병합은 precommit 과 commit 훅을 부르지 않고 pretxnopen, pretxncommit, pretxnclose, txnclose 순서로 부른다. 거절하면 전부 취소. */
class MergeHooksTest {
    private static final String RC = "[hooks]\npre-commit = sh .hg/h.sh pre-commit\nprecommit = sh .hg/h.sh precommit\n"
            + "pretxnopen = sh .hg/h.sh pretxnopen\npretxncommit = sh .hg/h.sh pretxncommit\npretxnclose = sh .hg/h.sh pretxnclose\n"
            + "txnclose = sh .hg/h.sh txnclose\ntxnabort = sh .hg/h.sh txnabort\ncommit = sh .hg/h.sh commit\npost-commit = sh .hg/h.sh post-commit\n"
            + "pretxnclose-phase = sh .hg/h.sh pretxnclose-phase\ntxnclose-phase = sh .hg/h.sh txnclose-phase\n";
    private static final String SCRIPT = "echo \"$1 HG_NODE=$HG_NODE HG_PARENT1=$HG_PARENT1 HG_PARENT2=$HG_PARENT2 HG_TXNNAME=$HG_TXNNAME"
            + " HG_OLDPHASE=$HG_OLDPHASE HG_PHASE=$HG_PHASE HG_PHASES_MOVED=$HG_PHASES_MOVED"
            + " TIP=$(HGRCPATH= hg log -r tip -T '{node}' 2>/dev/null)\" >> .hg/hooklog\n"
            + "[ -f .hg/fail-$1 ] && exit 1\nexit 0\n";

    private static OpenRepo prepare(S13Golden.Scene s, String failing) throws Exception {
        OpenRepo first = S13Golden.open(s);
        Path hg = first.layout().hgDir();
        Files.writeString(hg.resolve("hgrc"), RC);
        Files.writeString(hg.resolve("h.sh"), SCRIPT);
        if (failing != null) {
            Files.writeString(hg.resolve("fail-" + failing), "x");
        }
        return OpenRepo.open(first.layout().root(), io.github.search5.hg4j.HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static S13Golden.Scene scene(String id) throws Exception {
        for (S13Golden.Scene s : S13Golden.scenes()) {
            if (s.id().equals(id)) {
                return s;
            }
        }
        throw new IllegalArgumentException(id);
    }

    private static MergeLander.Request mergeRequest(S13Golden.Scene s) {
        for (Map<?, ?> op : s.ops()) {
            Map<?, ?> a = (Map<?, ?>) op.get("args");
            if ("merge".equals(a.get("op")) && !Boolean.TRUE.equals(a.get("squash"))) {
                return MergeReplayVectorTest.request(a, (Map<?, ?>) op.get("expected"), null);
            }
        }
        throw new IllegalArgumentException("no merge");
    }

    private static List<String> log(OpenRepo repo) throws Exception {
        Path f = repo.layout().hgDir().resolve("hooklog");
        return Files.exists(f) ? Files.readAllLines(f, StandardCharsets.UTF_8).stream().map(l -> l.split(" ")[0]).toList() : List.of();
    }

    @Test
    void orderWithoutPrecommitAndCommit() throws Exception {
        S13Golden.Scene s = scene("hk-merge-ok");
        OpenRepo repo = prepare(s, null);
        MergeLander.Result r = MergeLander.run(repo, mergeRequest(s));
        assertThat(r.status).isEqualTo(MergeLander.Status.CREATED);
        assertThat(log(repo)).containsExactly("pretxnopen", "pretxncommit", "pretxnclose-phase", "pretxnclose", "txnclose-phase", "txnclose");
        String line = Files.readAllLines(repo.layout().hgDir().resolve("hooklog")).get(1);
        assertThat(line).contains("HG_NODE=" + r.steps.get(0).nodeHex()).contains("HG_PARENT1=").contains("HG_PARENT2=");
    }

    @Test
    void rejectionCancelsEverything() throws Exception {
        for (String failing : List.of("pretxnopen", "pretxncommit", "pretxnclose")) {
            S13Golden.Scene s = scene("hk-merge-ok");
            OpenRepo repo = prepare(s, failing);
            int before = io.github.search5.hg4j.internal.query.RepoState.of(repo).count();
            assertThatThrownBy(() -> MergeLander.run(repo, mergeRequest(s))).satisfies(e -> assertThat(
                    e instanceof MergeModel.Refused r ? r.kind() : ((io.github.search5.hg4j.internal.txn.TxnException) e).kind())
                            .isEqualTo(HgErrorKind.HOOK));
            assertThat(io.github.search5.hg4j.internal.query.RepoState.of(repo).count()).as("실패 훅 " + failing).isEqualTo(before);
        }
    }

    /** S03 8.4 의 병합 줄: bookmark 이동과 phase 가 함께면 {@code pretxnclose-bookmark} 가 {@code pretxnclose-phase} 앞이다. */
    @Test
    void bookmarkHooksComeBeforePhaseHooks() throws Exception {
        S13Golden.Scene s = scene("hk-merge-ok");
        OpenRepo repo = prepare(s, null);
        Path rc = repo.layout().hgDir().resolve("hgrc");
        Files.writeString(rc, RC + "pretxnclose-bookmark = sh .hg/h.sh pretxnclose-bookmark\n"
                + "txnclose-bookmark = sh .hg/h.sh txnclose-bookmark\n");
        repo = OpenRepo.open(repo.layout().root(), repo.environment());
        MergeLander.Request q = mergeRequest(s);
        q.bookmark = "audb1b".getBytes(StandardCharsets.UTF_8);
        q.expected = new io.github.search5.hg4j.internal.commit.CommitRequests.BookmarkExpectation.Absent(); // 새 이름은 "없어야 함"을 줄 때만 만든다(S14 C-24)
        assertThat(MergeLander.run(repo, q).status).isEqualTo(MergeLander.Status.CREATED);
        assertThat(log(repo)).containsExactly("pretxnopen", "pretxncommit", "pretxnclose-bookmark", "pretxnclose-phase", "pretxnclose",
                "txnclose-bookmark", "txnclose-phase", "txnclose");
    }

    @Test
    void dryRunCallsNoHooksAndWritesNothing() throws Exception {
        S13Golden.Scene s = scene("hk-merge-ok");
        OpenRepo repo = prepare(s, null);
        MergeLander.Request q = mergeRequest(s);
        q.dryRun = true;
        MergeLander.Result r = MergeLander.run(repo, q);
        assertThat(r.status).isEqualTo(MergeLander.Status.CREATED);
        assertThat(log(repo)).isEmpty();
        assertThat(Files.exists(repo.layout().hgDir().resolve("store/lock"))).isFalse();
    }

    @Test
    void graftIsOneTransactionNamedGraftWithOnePretxncommitPerSource() throws Exception {
        S13Golden.Scene s = scene("old-R01-plain");
        OpenRepo repo = prepare(s, null);
        Map<?, ?> op = null;
        for (Map<?, ?> o : s.ops()) {
            if ("graft".equals(((Map<?, ?>) o.get("args")).get("op"))) {
                op = o;
                break;
            }
        }
        MergeLander.Request q = MergeReplayVectorTest.request((Map<?, ?>) op.get("args"), (Map<?, ?>) op.get("expected"), null);
        MergeLander.Result r = MergeLander.run(repo, q);
        assertThat(r.steps).hasSize(2);
        assertThat(log(repo)).containsExactly("pretxnopen", "pretxncommit", "pretxncommit", "pretxnclose-phase", "pretxnclose-phase", "pretxnclose",
                "txnclose-phase", "txnclose-phase", "txnclose");
        assertThat(Files.readAllLines(repo.layout().hgDir().resolve("hooklog")).get(0)).contains("HG_TXNNAME=graft");
    }

    private static List<String> lines(OpenRepo repo) throws Exception {
        Path f = repo.layout().hgDir().resolve("hooklog");
        return Files.exists(f) ? Files.readAllLines(f, StandardCharsets.UTF_8) : List.of();
    }

    private static String field(String line, String key) {
        for (String w : line.split(" ")) {
            if (w.startsWith(key + "=")) {
                return w.substring(key.length() + 1);
            }
        }
        return null;
    }

    /** X-5, X-4: 여러 changeset(graft)은 모두 쓴 뒤 순서대로 pretxncommit 을 부르고 각 훅은 새 changeset 을 모두 본다(HG_PENDING). */
    @Test
    void pretxncommitRunsAfterAllChangesetsAreWritten() throws Exception {
        S13Golden.Scene s = scene("old-R01-plain");
        OpenRepo repo = prepare(s, null);
        Map<?, ?> op = null;
        for (Map<?, ?> o : s.ops()) {
            if ("graft".equals(((Map<?, ?>) o.get("args")).get("op"))) {
                op = o;
                break;
            }
        }
        MergeLander.Result r = MergeLander.run(repo, MergeReplayVectorTest.request((Map<?, ?>) op.get("args"), (Map<?, ?>) op.get("expected"), null));
        String last = r.steps.get(r.steps.size() - 1).nodeHex();
        List<String> commits = lines(repo).stream().filter(l -> l.startsWith("pretxncommit ")).toList();
        assertThat(commits).hasSize(2);
        assertThat(commits).extracting(l -> field(l, "HG_NODE")).containsExactly(r.steps.get(0).nodeHex(), r.steps.get(1).nodeHex());
        assertThat(commits).extracting(l -> field(l, "TIP")).as("두 훅 모두 마지막 새 changeset 까지 본다").containsOnly(last);
    }

    /** W-1, W-3, S14 H-4: 게시 선택에서 새 changeset 은 public 이 되므로 phase 훅이 없고 draft 였던 조상마다 draft 에서 public 으로 돈다. */
    @Test
    void publishRunsPhaseHooksOnlyForExistingAncestors() throws Exception {
        S13Golden.Scene s = scene("hk-merge-ok");
        OpenRepo repo = prepare(s, null);
        MergeLander.Request q = mergeRequest(s);
        q.publish = true;
        MergeLander.Result r = MergeLander.run(repo, q);
        assertThat(r.published).isTrue();
        String merged = r.steps.get(0).nodeHex();
        List<String> all = lines(repo);
        List<String> pre = all.stream().filter(l -> l.startsWith("pretxnclose-phase ")).toList();
        List<String> post = all.stream().filter(l -> l.startsWith("txnclose-phase ")).toList();
        assertThat(pre).as("새 changeset 은 public 이므로 phase 훅이 없다").noneMatch(l -> merged.equals(field(l, "HG_NODE")));
        assertThat(pre).hasSize(3).allMatch(l -> "draft".equals(field(l, "HG_OLDPHASE")) && "public".equals(field(l, "HG_PHASE")));
        assertThat(post).extracting(l -> field(l, "HG_NODE")).containsExactlyElementsOf(pre.stream().map(l -> field(l, "HG_NODE")).toList());
        io.github.search5.hg4j.internal.query.RepoState st = io.github.search5.hg4j.internal.query.RepoState.of(repo);
        assertThat(st.phases()[st.revlog().find(java.util.HexFormat.of().parseHex(merged))]).isZero();
        List<String> names = all.stream().map(l -> l.split(" ")[0]).toList();
        assertThat(names.indexOf("pretxnclose-phase")).isGreaterThan(names.indexOf("pretxncommit"));
        assertThat(names.lastIndexOf("pretxnclose-phase")).isLessThan(names.indexOf("pretxnclose"));
        assertThat(names.indexOf("txnclose-phase")).isGreaterThan(names.indexOf("pretxnclose"));
        assertThat(names.lastIndexOf("txnclose-phase")).isLessThan(names.indexOf("txnclose"));
    }

    /** 게시 선택이 없을 때 새 draft changeset 의 phase 훅: 옛 phase 는 빈 값, 새 phase 는 draft(S14 H-4). */
    @Test
    void newDraftChangesetRunsPhaseHooksFromEmptyOldPhase() throws Exception {
        S13Golden.Scene s = scene("hk-merge-ok");
        OpenRepo repo = prepare(s, null);
        MergeLander.Result r = MergeLander.run(repo, mergeRequest(s));
        List<String> pre = lines(repo).stream().filter(l -> l.startsWith("pretxnclose-phase ")).toList();
        assertThat(pre).hasSize(1);
        assertThat(field(pre.get(0), "HG_NODE")).isEqualTo(r.steps.get(0).nodeHex());
        assertThat(field(pre.get(0), "HG_OLDPHASE")).isEmpty();
        assertThat(field(pre.get(0), "HG_PHASE")).isEqualTo("draft");
    }
}
