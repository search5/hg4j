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

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.model.MergeOutcome;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** V21: 표시 라벨 검사(R3-28), 그 밖의 S13 큰 글과 구조 규칙. */
class MergeV21RulesTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    static final HgUser USER_FOR_TESTS = USER;
    static final OffsetDateTime WHEN_FOR_TESTS = WHEN;

    static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    static String commit(Hg hg, ParentSpec parent, String msg, String path, String text) throws Exception {
        return hg.commit().setParent(parent).setUser(USER).setMessage(msg).setDate(WHEN)
                .addChange(new FileChange.Put(path, FileContent.of(text.getBytes()), null)).call().node().toHex();
    }

    /** 같은 줄을 서로 다르게 바꾼 두 head(내용 충돌). */
    private static String[] conflictingHeads(Hg hg) throws Exception {
        String base = commit(hg, new ParentSpec.Root(), "base", "a", "1\n2\n3\n");
        String ours = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "ours", "a", "1\nO\n3\n");
        String theirs = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "theirs", "a", "1\nT\n3\n");
        return new String[] {ours, theirs};
    }

    /** R3-28: 표시 라벨에 개행, 캐리지 리턴, NUL 이 있으면 표시 줄 구조를 깨므로 거절한다(설정 값 오류). 저장소와 결과는 그대로. */
    @Test
    void 개행과_NUL_이_든_표시_라벨은_거절한다() throws Exception {
        Path work = SafeFiles.newTempDir("v21lb");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options()).call()) {
            String[] h = conflictingHeads(hg);
            String before = MergePublicApiTest.snapshot(work.resolve("r"));
            for (String bad : new String[] {"a\nb", "a\rb", "a\0b", "\n", "x\r\n"}) {
                for (boolean ours : new boolean[] {true, false}) {
                    String lo = ours ? bad : "ours";
                    String lt = ours ? "theirs" : bad;
                    assertThatThrownBy(() -> hg.treeMerge().setOurs(NodeId.fromHex(h[0])).setTheirs(NodeId.fromHex(h[1])).setMarkerLabels(lo, lt).call())
                            .as("tree [" + bad.replace("\n", "\\n").replace("\r", "\\r").replace("\0", "\\0") + "]").isInstanceOfSatisfying(HgException.class,
                                    e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CONFIG));
                    for (boolean dry : new boolean[] {true, false}) {
                        assertThatThrownBy(() -> hg.merge().setP1(NodeId.fromHex(h[0])).setP2(NodeId.fromHex(h[1])).setUser(USER).setMessage("m")
                                .setDate(WHEN).setMarkerLabels(lo, lt).setDryRun(dry).call()).isInstanceOfSatisfying(HgException.class,
                                        e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CONFIG));
                    }
                }
            }
            assertThat(MergePublicApiTest.snapshot(work.resolve("r"))).isEqualTo(before);
            // 줄바꿈 없는 라벨(공백, 탭, 비ASCII 포함)은 그대로 표시에 들어간다
            var r = hg.treeMerge().setOurs(NodeId.fromHex(h[0])).setTheirs(NodeId.fromHex(h[1])).setMarkerLabels("우리 \t쪽", "their side").call();
            assertThat(r.conflicts()).hasSize(1);
            MergeOutcome out = hg.merge().setP1(NodeId.fromHex(h[0])).setP2(NodeId.fromHex(h[1])).setUser(USER).setMessage("m").setDate(WHEN)
                    .setMarkerLabels("ok", "ok2").setDryRun(true).call();
            assertThat(out).isInstanceOf(MergeOutcome.Conflicted.class);
        }
        SafeFiles.deleteTree(work);
    }

    /**
     * X-12: 파일 하나의 줄 병합 도중에도 취소에 응한다. 112 MiB 글 셋(64바이트 줄)의 병합은 끝까지 몇 초 걸리는데, 시작 0.3초 뒤에 취소하면 파일이 끝나기를
     * 기다리지 않고 곧 {@code CANCELLED} 로 끝난다(시험 기준 5초 안, 여기서는 전체 시간의 절반 안). 저장소는 그대로다.
     */
    @Test
    @org.junit.jupiter.api.Tag("slow")
    void 줄_병합_도중에_취소하면_파일이_끝나기를_기다리지_않는다() throws Exception {
        Path work = SafeFiles.newTempDir("v21cx");
        long size = 112L << 20;
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options()).call()) {
            String base = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("base").setDate(WHEN)
                    .addChange(new FileChange.Put("big.txt", MergeBigChainHeavyTest.changed(size, 64, l -> false), null)).call().node().toHex();
            String ours = hg.commit().setParent(new ParentSpec.Node(NodeId.fromHex(base))).setUser(USER).setMessage("o").setDate(WHEN)
                    .addChange(new FileChange.Put("big.txt", MergeBigChainHeavyTest.changed(size, 64, l -> l == 0), null)).call().node().toHex();
            long lines = size / 64;
            String theirs = hg.commit().setParent(new ParentSpec.Node(NodeId.fromHex(base))).setUser(USER).setMessage("t").setDate(WHEN)
                    .addChange(new FileChange.Put("big.txt", MergeBigChainHeavyTest.changed(size, 64, l -> l == lines - 1), null)).call().node().toHex();
            String before = MergePublicApiTest.snapshot(work.resolve("r"));
            // the cancellation check is polled while the lines are merged; count the polls of a whole merge, so the test does not depend on how long a merge takes
            java.util.concurrent.atomic.AtomicLong polls = new java.util.concurrent.atomic.AtomicLong();
            hg.merge().setP1(NodeId.fromHex(ours)).setP2(NodeId.fromHex(theirs)).setUser(USER).setMessage("m").setDate(WHEN).setDryRun(true)
                    .setProgressMonitor(() -> {
                        polls.incrementAndGet();
                        return false;
                    }).call();
            long full = polls.get();
            assertThat(full).as("a whole merge of this input polls the cancellation check many times").isGreaterThan(100);
            for (boolean dry : new boolean[] {true, false}) {
                java.util.concurrent.atomic.AtomicLong seen = new java.util.concurrent.atomic.AtomicLong();
                long cancelAt = full / 10;
                io.github.search5.hg4j.HgProgressMonitor mon = () -> seen.incrementAndGet() > cancelAt;
                assertThatThrownBy(() -> hg.merge().setP1(NodeId.fromHex(ours)).setP2(NodeId.fromHex(theirs)).setUser(USER).setMessage("m")
                        .setDate(WHEN).setDryRun(dry).setProgressMonitor(mon).call())
                        .isInstanceOfSatisfying(io.github.search5.hg4j.errors.HgCancelledException.class,
                                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CANCELLED));
                assertThat(seen.get()).as("polls until the merge stopped (a whole merge polls " + full + " times)").isLessThan(full / 2);
            }
            assertThat(MergePublicApiTest.snapshot(work.resolve("r"))).isEqualTo(before);
            assertThat(java.nio.file.Files.exists(work.resolve("r/.hg/store/journal"))).isFalse();
        }
        SafeFiles.deleteTree(work);
    }

    /**
     * M-5a: 힙 부족은 병합뿐 아니라 graft, squash, tree 시험, 미리 보기에서도 {@code RESOURCE} 거절이다(저장소 불변, journal 과 잠금이 남지 않음, JVM 은
     * 산다). 주입을 끄면 같은 요청이 성공한다.
     */
    @Test
    void 힙_부족_주입은_graft_squash_tree_미리_보기에서도_resource_거절이다() throws Exception {
        Path work = SafeFiles.newTempDir("v21oom");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options()).call()) {
            String base = commit(hg, new ParentSpec.Root(), "base", "a", "1\n2\n3\n4\n5\n");
            String dest = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "dest", "a", "0\n2\n3\n4\n5\n");
            String src = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "src", "a", "1\n2\n3\n4\nX\n");
            Path repo = work.resolve("r");
            String before = MergePublicApiTest.snapshot(repo);
            record Op(String name, boolean write, org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {}
            java.util.List<Op> ops = java.util.List.of(
                    new Op("graft", true, () -> hg.graft().setDestination(NodeId.fromHex(dest)).setSources(java.util.List.of(NodeId.fromHex(src))).call()),
                    new Op("graft 미리 보기", false, () -> hg.graft().setDestination(NodeId.fromHex(dest)).setSources(java.util.List.of(NodeId.fromHex(src)))
                            .setDryRun(true).call()),
                    new Op("squash", true, () -> hg.squash().setP1(NodeId.fromHex(dest)).setP2(NodeId.fromHex(src)).setUser(USER).setMessage("m")
                            .setDate(WHEN).call()),
                    new Op("merge 미리 보기", false, () -> hg.merge().setP1(NodeId.fromHex(dest)).setP2(NodeId.fromHex(src)).setUser(USER).setMessage("m")
                            .setDate(WHEN).setDryRun(true).call()),
                    new Op("tree", false, () -> hg.treeMerge().setOurs(NodeId.fromHex(dest)).setTheirs(NodeId.fromHex(src)).call()));
            for (Op op : ops) {
                for (String stage : op.write() ? new String[] {"plan", "write", "manifest", "changelog", "hook"} : new String[] {"plan"}) {
                    MergeLander.injectHeapExhaustion = stage;
                    try {
                        assertThatThrownBy(op.call(), op.name() + " " + stage).isInstanceOfSatisfying(HgException.class,
                                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.RESOURCE));
                    } finally {
                        MergeLander.injectHeapExhaustion = null;
                    }
                    assertThat(MergePublicApiTest.snapshot(repo)).as(op.name() + " " + stage + " 저장소 불변").isEqualTo(before);
                }
            }
            // 주입을 끄면 같은 요청이 성공한다(잠금이 남지 않았다)
            assertThat(hg.graft().setDestination(NodeId.fromHex(dest)).setSources(java.util.List.of(NodeId.fromHex(src))).call())
                    .isInstanceOf(io.github.search5.hg4j.model.GraftOutcome.Applied.class);
        }
        SafeFiles.deleteTree(work);
    }

    private static String sh(Path dir, String script) throws Exception {
        String prelude = "export HGRCPATH= HGUSER=t LC_ALL=C.UTF-8\nhg() { (ulimit -v 4000000; command /usr/bin/hg \"$@\"); }\n";
        Process p = new ProcessBuilder("bash", "-c", prelude + script).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertThat(p.waitFor()).as(out).isZero();
        return out.strip();
    }

    /**
     * R3b2-37, M-5: 크기 판정은 filelog 에 적힌 크기를 쓰는데 그 크기는 복사 기록 머리를 포함한다(실제 hg 의 {@code debugdata} 가 머리를 포함해 보임). 한도
     * 정확히 N 바이트인 내용은 머리가 있어도 보장 크기 안이고(병합이 이어져 내용 충돌이 된다), N+1 바이트는 머리가 있든 없든 toolarge 다.
     */
    @Test
    void 복사_기록_머리가_있어도_정확히_한도_바이트의_내용은_보장_크기_안이다() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(java.nio.file.Files.isExecutable(Path.of("/usr/bin/hg")));
        int n = 5000;
        Path work = SafeFiles.newTempDir("v21hd");
        try {
            Path r = java.nio.file.Files.createDirectories(work.resolve("r"));
            sh(r, "hg init .\necho x > a; echo y > b; hg add a b; hg commit -m base -d '0 0'\n"
                    + "hg cp -f a b; head -c " + (n - 1) + " /dev/zero | tr '\\0' 'o' > b; echo >> b; hg commit -m ours -d '1 0'\n"
                    + "hg up -q 0; hg cp -f a b; head -c " + (n - 1) + " /dev/zero | tr '\\0' 'p' > b; echo >> b; hg commit -m theirs -d '2 0'\n"
                    + "hg up -q 0; hg cp -f a b; head -c " + n + " /dev/zero | tr '\\0' 'q' > b; echo >> b; hg commit -m big -d '3 0'\n"
                    + "hg up -q 0; head -c " + n + " /dev/zero | tr '\\0' 'r' > b; echo >> b; hg commit -m bigplain -d '4 0'\n");
            String[] sizes = sh(r, "hg debugdata b 1 | wc -c; hg cat -r 1 b | wc -c").split("\\s+");
            assertThat(Long.parseLong(sizes[0])).as("적힌 크기는 복사 기록 머리를 포함한다").isGreaterThan(n);
            assertThat(Long.parseLong(sizes[1])).as("내용은 N 바이트").isEqualTo(n);
            String ours = sh(r, "hg log -r 1 -T '{node}'");
            String theirs = sh(r, "hg log -r 2 -T '{node}'");
            String big = sh(r, "hg log -r 3 -T '{node}'");
            String bigplain = sh(r, "hg log -r 4 -T '{node}'");
            OpenOptions o = OpenOptions.defaults().environment(HgEnvironment.builder()
                    .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                    .limits(io.github.search5.hg4j.HgLimits.builder().mergeFileMaxBytes(n).build()).build());
            try (Hg hg = Hg.open(r, o)) {
                MergeOutcome ok = hg.merge().setP1(NodeId.fromHex(ours)).setP2(NodeId.fromHex(theirs)).setUser(USER).setMessage("m").setDate(WHEN)
                        .setDryRun(true).call();
                assertThat(ok).as("정확히 N 바이트(머리 포함 N+머리)").isInstanceOf(MergeOutcome.Conflicted.class);
                assertThatThrownBy(() -> hg.merge().setP1(NodeId.fromHex(big)).setP2(NodeId.fromHex(theirs)).setUser(USER).setMessage("m").setDate(WHEN)
                        .setDryRun(true).call()).as("N+1 바이트, 머리 있음").isInstanceOfSatisfying(HgException.class,
                                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.TOO_LARGE));
                assertThatThrownBy(() -> hg.merge().setP1(NodeId.fromHex(bigplain)).setP2(NodeId.fromHex(theirs)).setUser(USER).setMessage("m").setDate(WHEN)
                        .setDryRun(true).call()).as("N+1 바이트, 머리 없음").isInstanceOfSatisfying(HgException.class,
                                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.TOO_LARGE));
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
