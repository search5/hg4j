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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.model.PullResult;
import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.write.BookmarkExpectation;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 238.1 의 시험 공백 가운데 bookmark, phase, pull 쪽(S08 R-43, R-58, R-112; S10 B-46, B-97, B-111, B-113, B-114). */
class GapTbBookmarkRulesTest {
    private static final HgUser USER = new HgUser("t <t@x>");

    @TempDir
    Path work;

    private static Hg open(Path repo, Predicate<String> excluded) throws Exception {
        var env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allowLocalSources(true).build());
        if (excluded != null) {
            env.bookmarkExclusion(excluded);
        }
        return Hg.open(repo, OpenOptions.defaults().environment(env.build()));
    }

    private Path init(String name) throws Exception {
        Path r = work.resolve(name);
        Hg.init().setDirectory(r).call().close();
        return r;
    }

    private static NodeId commit(Hg h, NodeId parent, String file) throws Exception {
        return h.commit().setParent(parent == null ? new ParentSpec.Root() : new ParentSpec.Node(parent)).setUser(USER)
                .setMessage(file).addChange(new FileChange.Put(file, FileContent.of(file.getBytes(StandardCharsets.UTF_8)), null))
                .call().node();
    }

    private static void marks(Path repo, String... nodeAndName) throws IOException {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < nodeAndName.length; i += 2) {
            b.append(nodeAndName[i]).append(' ').append(nodeAndName[i + 1]).append('\n');
        }
        Files.writeString(repo.resolve(".hg/bookmarks"), b.toString());
    }

    private static List<String> names(Path repo) throws IOException {
        Path f = repo.resolve(".hg/bookmarks");
        return Files.exists(f) ? Files.readAllLines(f).stream().map(l -> l.substring(41)).sorted().toList() : List.of();
    }

    /** S10 B-46(S14 C-26): 옮긴 이름과 몸이 같은 갈라진 이름 중 새 커밋의 조상을 가리키는 것만 지운다. */
    @Test
    void aCommitThatMovesABookmarkRemovesDivergentNamesPointingAtAncestors() throws Exception {
        Path r = init("r");
        try (Hg h = Hg.open(r)) {
            NodeId base = commit(h, null, "a");
            NodeId tip = commit(h, base, "b");
            NodeId side = commit(h, base, "side");
            marks(r, tip.toString(), "main", base.toString(), "main@old", side.toString(), "main@side", base.toString(), "other@old");
            h.commit().setParent(new ParentSpec.Node(tip)).setUser(USER).setMessage("c")
                    .addChange(new FileChange.Put("c", FileContent.of(new byte[] {1}), null))
                    .setBookmark("main", new BookmarkExpectation.At(tip)).call();
        }
        assertThat(names(r)).containsExactly("main", "main@side", "other@old");
    }

    /** S08 R-43: 요청한 head 까지만 받고, 받지 않은 changeset 을 가리키는 원격 bookmark 는 건너뛴다. */
    @Test
    void aBookmarkOnAChangesetThatWasNotPulledIsSkipped() throws Exception {
        Path src = init("src");
        Path dst = init("dst");
        NodeId wanted;
        try (Hg h = Hg.open(src)) {
            NodeId base = commit(h, null, "a");
            wanted = commit(h, base, "b");
            NodeId other = commit(h, base, "c");
            marks(src, wanted.toString(), "in", other.toString(), "out");
        }
        try (Hg h = open(dst, null)) {
            PullResult res = h.pull().setSource(src.toString()).setRevisions(List.of(wanted.toString())).call();
            assertThat(res.newNodes()).hasSize(2).contains(wanted);
        }
        assertThat(names(dst)).containsExactly("in");
    }

    /** S08 R-58: 가져온 bookmark 를 저장소 설정의 {@code pretxnclose-bookmark} 훅이 거절하면 pull 전체가 반영되지 않는다. */
    @Test
    void aPreHookRejectsThePulledBookmark() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        Path src = init("src");
        Path dst = init("dst");
        try (Hg h = Hg.open(src)) {
            marks(src, commit(h, null, "a").toString(), "main");
        }
        Files.writeString(dst.resolve(".hg/hgrc"), "[hooks]\npretxnclose-bookmark = exit 1\n");
        try (Hg h = open(dst, null)) {
            assertThatThrownBy(() -> h.pull().setSource(src.toString()).call()).hasMessageContaining("pretxnclose-bookmark");
        }
        assertThat(names(dst)).isEmpty();
        assertThat(TestHg.run(dst, "log", "-T", "x").out()).isEmpty();
    }

    /** S10 B-114, B-111: 제외 이름은 pull 이 옮기지도 갈라진 이름을 만들지도 않고, fork 에 복사되지 않는다. */
    @Test
    void excludedNamesTakeNoPartInPullMergingOrFork() throws Exception {
        Path src = init("src");
        NodeId base;
        NodeId left;
        try (Hg h = Hg.open(src)) {
            base = commit(h, null, "a");
            left = commit(h, base, "b");
        }
        Path dst = work.resolve("dst");
        marks(src, base.toString(), "yona/x", base.toString(), "m");
        try (Hg h = open(src, null)) {
            h.fork().setDestination(dst).call();
        }
        NodeId mine;
        try (Hg h = Hg.open(dst)) {
            mine = commit(h, base, "mine");
        }
        marks(dst, mine.toString(), "yona/x", mine.toString(), "m");
        marks(src, left.toString(), "yona/x", left.toString(), "m");
        try (Hg h = open(dst, n -> n.startsWith("yona/"))) {
            h.pull().setSource(src.toString()).call();
        }
        // 제외하지 않은 m 은 갈라진 이름이 생기고 yona/x 는 그대로다
        assertThat(names(dst)).contains("m", "yona/x").anyMatch(n -> n.startsWith("m@")).noneMatch(n -> n.startsWith("yona/x@"));
        assertThat(Files.readString(dst.resolve(".hg/bookmarks"))).contains(mine + " yona/x\n");
        Path forked = work.resolve("forked");
        try (Hg h = open(src, n -> n.startsWith("yona/"))) {
            h.fork().setDestination(forked).call();
        }
        assertThat(names(forked)).containsExactly("m");
    }

    /**
     * S10 B-114(2026-12-11 정정: 갈라진 이름 규칙의 제외 판정은 교환에만 쓴다): 로컬에서 놓기(5.3, B-42)는 제외 판정을 보지 않는다.
     * 제외 이름을 놓을 때도 같은 몸의 갈라진 이름 정리(F)가 그대로 일어나고, 5.2 의 이름 검사(B-40)도 그대로 한다.
     */
    @Test
    void localSettingIgnoresTheExclusionPredicate() throws Exception {
        Path r = init("r");
        NodeId base;
        NodeId tip;
        try (Hg h = Hg.open(r)) {
            base = commit(h, null, "a");
            tip = commit(h, base, "b");
        }
        marks(r, base.toString(), "yona/x", base.toString(), "yona/x@old");
        try (Hg h = open(r, n -> n.startsWith("yona/"))) {
            h.bookmark().setName("yona/x").setTarget(tip).call();
            assertThatThrownBy(() -> h.bookmark().setName("yona/a:b").setTarget(tip).call()).hasMessageContaining("cannot be used in a name");
        }
        assertThat(names(r)).containsExactly("yona/x");
    }

    /** S10 B-113: 제외는 이름에만 적용된다. 그 이름만 가리키는 changeset 은 그대로 나간다. */
    @Test
    void theChangesetUnderAnExcludedNameStillTravels() throws Exception {
        Path src = init("src");
        Path dst = init("dst");
        NodeId only;
        try (Hg h = Hg.open(src)) {
            only = commit(h, commit(h, null, "a"), "b");
        }
        marks(src, only.toString(), "yona/only");
        try (Hg h = open(dst, n -> n.startsWith("yona/"))) {
            assertThat(h.pull().setSource(src.toString()).call().newNodes()).contains(only);
        }
        Path forked = work.resolve("forked");
        try (Hg h = open(src, n -> n.startsWith("yona/"))) {
            h.fork().setDestination(forked).call();
        }
        try (Hg h = Hg.open(forked)) {
            commit(h, only, "child"); // 부모로 쓸 수 있다
        }
        assertThat(names(forked)).isEmpty();
    }

    private static long storeBytes(Path repo) throws IOException {
        try (Stream<Path> s = Files.walk(repo.resolve(".hg/store"))) {
            return s.filter(p -> p.toString().endsWith(".i") || p.toString().endsWith(".d")).mapToLong(p -> p.toFile().length()).sum();
        }
    }

    /** S08 R-112: pull 해 저장한 크기는 실제 hg 의 pull 과 비슷하다(S01 Q-5 의 기준 1.25 배 + 4096). */
    @Test
    void thePulledStoreIsAboutAsLargeAsHgs() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        Path src = work.resolve("src");
        assertThat(TestHg.run(work, "init", "-q", "src").rc()).isZero();
        java.util.Random rnd = new java.util.Random(7);
        List<String> lines = new java.util.ArrayList<>();
        for (int i = 0; i < 3000; i++) {
            lines.add(Long.toHexString(rnd.nextLong()) + Long.toHexString(rnd.nextLong()));
        }
        for (int c = 0; c < 20; c++) {
            lines.set(rnd.nextInt(lines.size()), "changed " + c);
            Files.write(src.resolve("big"), lines);
            assertThat(TestHg.run(src, "commit", "-q", "-A", "-m", "c" + c, "-u", "t").rc()).isZero();
        }
        Path theirs = work.resolve("theirs");
        assertThat(TestHg.run(work, "init", "-q", "theirs").rc()).isZero();
        assertThat(TestHg.run(theirs, "pull", "-q", src.toString()).rc()).isZero();
        Path mine = init("mine");
        try (Hg h = open(mine, null)) {
            assertThat(h.pull().setSource(src.toString()).call().newNodes()).hasSize(20);
        }
        assertThat(storeBytes(mine)).isLessThanOrEqualTo(storeBytes(theirs) * 5 / 4 + 4096);
    }

    private static TreeMap<String, String> files(Path root) throws IOException {
        TreeMap<String, String> out = new TreeMap<>();
        try (Stream<Path> s = Files.walk(root)) {
            for (Path p : s.filter(Files::isRegularFile).toList()) {
                out.put(root.relativize(p).toString(), Files.size(p) + ":" + Files.getLastModifiedTime(p));
            }
        }
        return out;
    }

    /** S10 B-97: 읽기는 쓰지 않고, 거절된 쓰기는 임시 파일을 남기지 않으며, 하드 링크한 bookmarks, phaseroots 는 분리하고 쓴다. */
    @Test
    void bookmarkAndPhaseWritesSplitHardLinksAndLeaveNoTemporaries() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        Path r = init("r");
        NodeId one;
        NodeId two;
        try (Hg h = Hg.open(r)) {
            one = commit(h, null, "a");
            two = commit(h, one, "b");
            h.bookmark().setName("m").setTarget(one).call();
        }
        Path marks = r.resolve(".hg/bookmarks");
        Path roots = r.resolve(".hg/store/phaseroots");
        Path marksTwin = Files.createLink(work.resolve("marks.twin"), marks);
        Path rootsTwin = Files.createLink(work.resolve("roots.twin"), roots);
        byte[] marksBefore = Files.readAllBytes(marks);
        byte[] rootsBefore = Files.readAllBytes(roots);
        TreeMap<String, String> before = files(r);
        try (Hg h = Hg.open(r)) {
            h.bookmarks().call();
            assertThat(files(r)).isEqualTo(before);
            h.bookmark().setName("m").setTarget(two).call();
            h.phase().setRevisions(List.of(two)).setPhase(io.github.search5.hg4j.Phase.PUBLIC).call();
        }
        assertThat(Files.readAllBytes(marksTwin)).isEqualTo(marksBefore);
        assertThat(Files.readAllBytes(rootsTwin)).isEqualTo(rootsBefore);
        assertThat(Files.readAllBytes(roots)).isEmpty(); // 최소 내용
        Files.writeString(r.resolve(".hg/hgrc"), "[hooks]\npretxnclose = exit 1\n");
        TreeMap<String, String> committed = files(r);
        try (Hg h = Hg.open(r)) {
            assertThatThrownBy(() -> h.bookmark().setName("n").setTarget(two).call()).hasMessageContaining("pretxnclose");
        }
        assertThat(files(r).keySet()).allMatch(k -> committed.containsKey(k) || k.startsWith(".hg/store/undo")
                || k.startsWith(".hg/undo") || k.startsWith(".hg/cache"), "새 임시 파일이 없다");
        assertThat(names(r)).containsExactly("m");
    }
}
