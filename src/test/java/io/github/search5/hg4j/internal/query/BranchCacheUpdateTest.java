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

import io.github.search5.hg4j.BranchName;
import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Branch cache (S01 F-33a BC-5): the incremental update done on the write path, and a cache file whose key matches, must equal the
 * value computed from scratch. The comparison runs after every step of a random history that forks across changing branch names
 * and closes branches, including heads that become ancestors through a different branch.
 */
class BranchCacheUpdateTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private Path root;

    @AfterEach
    void tearDown() throws Exception {
        if (root != null) {
            SafeFiles.deleteTree(root);
        }
    }

    private static OpenOptions opts() {
        return OpenOptions.defaults().environment(HgEnvironment.builder().build());
    }

    private static NodeId commit(Hg hg, NodeId parent, String branch, boolean close, String message, int seq) throws Exception {
        var c = hg.commit().setUser(USER).setMessage(message)
                .setDate(OffsetDateTime.of(2023, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC).plusMinutes(seq))
                .setParent(parent == null ? new ParentSpec.Root() : new ParentSpec.Node(parent))
                .setBranch(new BranchName(branch))
                .addChange(new FileChange.Put("f" + seq, FileContent.of(("v" + seq + "\n").getBytes(StandardCharsets.UTF_8)), null));
        if (close) {
            c.setClose(true);
        }
        return c.call().node();
    }


    /** Random history generator that obeys the rules: a branch name cannot be created again, and only a branch head can be closed. */
    private static final class History {
        final Hg hg;
        final Random rnd;
        final List<NodeId> nodes = new ArrayList<>();
        final List<String> branch = new ArrayList<>();
        final List<Boolean> hasSameBranchChild = new ArrayList<>();
        int seq;
        int fresh;

        History(Hg hg, Random rnd) throws Exception {
            this.hg = hg;
            this.rnd = rnd;
            nodes.add(commit(hg, null, "default", false, "x".repeat(300_000), seq++));
            branch.add("default");
            hasSameBranchChild.add(false);
        }

        void step() throws Exception {
            int p = rnd.nextInt(3) == 0 ? rnd.nextInt(nodes.size()) : nodes.size() - 1;
            if (rnd.nextInt(9) == 0) {
                // merge of two different heads
                int q = rnd.nextInt(nodes.size());
                if (q != p) {
                    try {
                        var out = hg.merge().setP1(nodes.get(p)).setP2(nodes.get(q)).setUser(USER).setMessage("merge" + seq)
                                .setDate(OffsetDateTime.of(2023, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC).plusMinutes(seq++)).call();
                        if (out instanceof io.github.search5.hg4j.model.MergeOutcome.Created c && c.node() != null) {
                            add(c.node(), branch.get(p), p);
                            return;
                        }
                    } catch (io.github.search5.hg4j.errors.HgException e) {
                        // skip a pair that cannot be merged
                    }
                }
            }
            boolean newBranch = rnd.nextInt(4) == 0;
            String name = newBranch ? "n" + fresh++ : branch.get(p);
            boolean close = !newBranch && !hasSameBranchChild.get(p) && rnd.nextInt(5) == 0;
            add(commit(hg, nodes.get(p), name, close, "c" + seq, seq++), name, p);
        }

        private void add(NodeId n, String name, int parent) {
            nodes.add(n);
            branch.add(name);
            hasSameBranchChild.add(false);
            if (branch.get(parent).equals(name)) {
                hasSameBranchChild.set(parent, true);
            }
        }
    }

    private byte[] expectedFile(OpenRepo repo) throws Exception {
        BranchCache.Key key = BranchCache.key(repo.layout());
        assertThat(key).as("색인이 inline 이 아니어야 캐시를 쓴다").isNotNull();
        return BranchCache.serialize(key, BranchCache.compute(RepoState.of(repo)));
    }

    @Test
    void theWritePathKeepsTheFileEqualToAFullComputationAtEveryStep() throws Exception {
        root = SafeFiles.newTempDir("bcu");
        Path repo = root.resolve("r");
        Random rnd = new Random(7);
        int inc0 = BranchCache.incrementalUpdates();
        try (Hg hg = Hg.init().setDirectory(repo).setOptions(opts()).call()) {
            History h = new History(hg, rnd);
            OpenRepo open = OpenRepo.open(repo, HgEnvironment.builder().build());
            for (int i = 1; i <= 80; i++) {
                h.step();
                BranchCache.Key key = BranchCache.key(open.layout());
                BranchCache.Data cached = BranchCache.read(open.layout(), key);
                assertThat(cached).as("쓰기 직후 열쇠가 맞는 파일이 있다(단계 " + i + ")").isNotNull();
                assertThat(BranchCache.serialize(key, cached)).as("단계 " + i).isEqualTo(expectedFile(open));
            }
        }
        assertThat(BranchCache.incrementalUpdates() - inc0).as("대부분 증분으로 갱신").isGreaterThan(50);
    }

    @Test
    void updatingAnyOlderSnapshotGivesTheFullComputation() throws Exception {
        root = SafeFiles.newTempDir("bcu2");
        Path repo = root.resolve("r");
        Random rnd = new Random(11);
        List<BranchCache.Data> snaps = new ArrayList<>();
        try (Hg hg = Hg.init().setDirectory(repo).setOptions(opts()).call()) {
            History h = new History(hg, rnd);
            OpenRepo open = OpenRepo.open(repo, HgEnvironment.builder().build());
            snaps.add(BranchCache.compute(RepoState.of(open)));
            for (int i = 1; i <= 50; i++) {
                h.step();
                snaps.add(BranchCache.compute(RepoState.of(open)));
            }
            RepoState last = RepoState.of(open);
            BranchCache.Data full = BranchCache.compute(last);
            BranchCache.Key key = new BranchCache.Key(new byte[72], new byte[32]);
            for (int k = 0; k < snaps.size() - 1; k++) {
                BranchCache.Data up = BranchCache.update(last, snaps.get(k));
                assertThat(up).as("스냅샷 " + k).isNotNull();
                assertThat(BranchCache.serialize(key, up)).as("스냅샷 " + k).isEqualTo(BranchCache.serialize(key, full));
            }
        }
    }

    /**
     * A deterministic scenario that sends the incremental path through {@code removeAncestors}. The default head c1 is not a direct
     * parent of the merge m (default); it is an ancestor only through c2 on another branch (feat). A rule that only removes the new
     * revision's parents ({@code remove}) would not drop it, so c1 being absent from the result shows that the step removing
     * ancestors among the candidates really ran on the incremental path.
     */
    @Test
    void aHeadReachedOnlyThroughAnotherBranchIsRemovedByTheIncrementalPath() throws Exception {
        root = SafeFiles.newTempDir("bcu5");
        Path repo = root.resolve("r");
        try (Hg hg = Hg.init().setDirectory(repo).setOptions(opts()).call()) {
            NodeId c0 = commit(hg, null, "default", false, "x".repeat(300_000), 0); // rev 0
            NodeId c1 = commit(hg, c0, "default", false, "c1", 1); // rev 1: a head of default
            NodeId c1b = commit(hg, c0, "default", false, "c1b", 2); // rev 2: another head of default
            NodeId c2 = commit(hg, c1, "feat", false, "c2", 3); // rev 3: on feat, with c1 as parent
            OpenRepo open = OpenRepo.open(repo, HgEnvironment.builder().build());
            BranchCache.Data before = BranchCache.compute(RepoState.of(open));
            assertThat(headRevs(before, "default")).as("병합 전: default 의 head 는 c1, c1b").containsExactly(1, 2);
            int inc = BranchCache.incrementalUpdates();
            int full = BranchCache.fullUpdates();
            var merged = hg.merge().setP1(c1b).setP2(c2).setUser(USER).setMessage("m")
                    .setDate(OffsetDateTime.of(2023, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC).plusMinutes(9)).call();
            assertThat(merged).isInstanceOf(io.github.search5.hg4j.model.MergeOutcome.Created.class);
            assertThat(BranchCache.incrementalUpdates() - inc).as("쓰기 경로가 증분으로 갱신").isEqualTo(1);
            assertThat(BranchCache.fullUpdates() - full).as("처음부터 계산하지 않음").isZero();
            BranchCache.Key key = new BranchCache.Key(new byte[72], new byte[32]);
            RepoState now = RepoState.of(open);
            BranchCache.Data up = BranchCache.update(now, before);
            BranchCache.Data fresh = BranchCache.compute(now);
            assertThat(up).isNotNull();
            assertThat(headRevs(up, "default")).as("c1 은 c2 를 거쳐 병합 m(4)의 조상이라 head 가 아니다").containsExactly(4);
            assertThat(headRevs(up, "feat")).containsExactly(3);
            assertThat(BranchCache.serialize(key, up)).isEqualTo(BranchCache.serialize(key, fresh));
            assertThat(BranchCache.read(open.layout(), BranchCache.key(open.layout()))).isNotNull();
        }
    }

    private static List<Integer> headRevs(BranchCache.Data d, String branch) {
        for (BranchCache.Branch b : d.branches()) {
            if (new String(b.name(), StandardCharsets.UTF_8).equals(branch)) {
                return b.heads().stream().map(BranchCache.Head::rev).toList();
            }
        }
        return List.of();
    }

    @Test
    void anOldValueThatDoesNotMatchTheHistoryIsRefusedNotTrusted() throws Exception {
        root = SafeFiles.newTempDir("bcu3");
        Path repo = root.resolve("r");
        try (Hg hg = Hg.init().setDirectory(repo).setOptions(opts()).call()) {
            NodeId a = commit(hg, null, "default", false, "m", 0);
            OpenRepo open = OpenRepo.open(repo, HgEnvironment.builder().build());
            BranchCache.Data one = BranchCache.compute(RepoState.of(open));
            commit(hg, a, "default", false, "c1", 1);
            // A cache whose earlier revision's node was changed (built from a different history) is not used for an incremental update
            byte[] wrong = new byte[20];
            wrong[0] = 9;
            BranchCache.Data forged = new BranchCache.Data(one.count(), one.nonVisible(), one.obsolete(),
                    List.of(new BranchCache.Head(0, wrong, false)), one.branches());
            assertThat(BranchCache.update(RepoState.of(open), forged)).isNull();
        }
    }

    @Test
    void serializeAndParseRoundTripAndRejectDamage() throws Exception {
        root = SafeFiles.newTempDir("bcu4");
        Path repo = root.resolve("r");
        try (Hg hg = Hg.init().setDirectory(repo).setOptions(opts()).call()) {
            NodeId a = commit(hg, null, "default", false, "x".repeat(300_000), 0);
            commit(hg, a, "ünï branch", false, "c1", 1);
            OpenRepo open = OpenRepo.open(repo, HgEnvironment.builder().build());
            byte[] file = Files.readAllBytes(repo.resolve(".hg/cache/" + BranchCache.FILE_NAME));
            assertThat(BranchCache.parse(file)).isNotNull();
            for (int cut : new int[] {0, 1, 10, file.length / 2, file.length - 1}) {
                assertThat(BranchCache.parse(java.util.Arrays.copyOf(file, cut))).as("잘림 " + cut).isNull();
            }
            for (int at : new int[] {0, 30, file.length / 2, file.length - 5}) {
                byte[] bad = file.clone();
                bad[at] ^= 1;
                assertThat(BranchCache.parse(bad)).as("바뀐 바이트 " + at).isNull();
            }
            assertThat(BranchCache.parse("garbage\n".getBytes(StandardCharsets.US_ASCII))).isNull();
            assertThat(BranchCache.read(open.layout(), BranchCache.key(open.layout()))).isNotNull();
        }
    }
}
