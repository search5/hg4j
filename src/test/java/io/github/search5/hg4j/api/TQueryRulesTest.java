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
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.query.HeapInjection;
import io.github.search5.hg4j.query.ArchiveFormat;
import io.github.search5.hg4j.write.ParentSpec;
import io.github.search5.hg4j.write.FileChange;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** 조회와 S10 쓰기의 남은 시험 문장. 힙 부족 주입은 전역이라 직렬 묶음에서 돈다. */
@Tag("serial")
class TQueryRulesTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private Path work;
    private Path dir;
    private Hg hg;
    private NodeId base;
    private NodeId left;
    private NodeId right;

    @BeforeEach
    void setUp() throws Exception {
        work = SafeFiles.newTempDir("tquery");
        dir = work.resolve("r");
        hg = Hg.init().setDirectory(dir).call();
        base = commit(null, "dir/a", "base\n", "README", "r\n");
        left = commit(base, "dir/a", "left\n", "l", "l\n");
        right = commit(base, "dir/a", "right\n", "n", "n\n");
    }

    @AfterEach
    void tearDown() throws IOException {
        HeapInjection.at = null;
        hg.close();
        SafeFiles.deleteTree(work);
    }

    private NodeId commit(NodeId parent, String... files) throws Exception {
        var c = hg.commit().setParent(parent == null ? new ParentSpec.Root() : new ParentSpec.Node(parent)).setUser(USER).setMessage("m")
                .setDate(WHEN);
        for (int i = 0; i < files.length; i += 2) {
            c.addChange(new FileChange.Put(files[i], FileContent.of(files[i + 1].getBytes(StandardCharsets.UTF_8)), null));
        }
        return c.call().node();
    }

    /** 저장소의 모든 파일 이름과 크기, 내용 해시. */
    private List<String> snapshot() throws IOException {
        List<String> out = new ArrayList<>();
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path p : s.filter(Files::isRegularFile).sorted().toList()) {
                String rel = dir.relativize(p).toString();
                if (!rel.startsWith(".hg/cache") && !rel.startsWith(".hg/undo") && !rel.startsWith(".hg/store/undo")) {
                    out.add(rel + " " + java.util.Arrays.hashCode(Files.readAllBytes(p)));
                }
            }
        }
        return out;
    }

    // ---- S11 2절: setRevision(null) 은 setter 를 안 부른 것과 같다
    @Test
    void aNullRevisionIsTheSameAsNotCallingTheSetter() throws Exception {
        // 기본 개정은 작업 사본 부모다
        assumeThat(TestHg.available()).isTrue();
        assertThat(TestHg.run(dir, "update", "-q", "-r", left.toHex()).rc()).isZero();
        byte[] plain = hg.cat().setPath("dir/a").call();
        assertThat(hg.cat().setRevision((NodeId) null).setPath("dir/a").call()).isEqualTo(plain);
        assertThat(hg.cat().setRevision((RevisionSelector) null).setPath("dir/a").call()).isEqualTo(plain);
        List<String> listed = new ArrayList<>();
        try (var c = hg.manifest().call()) {
            c.iterator().forEachRemaining(e -> listed.add(e.toString()));
        }
        for (ManifestCommand m : List.of(hg.manifest().setRevision((NodeId) null), hg.manifest().setRevision((RevisionSelector) null))) {
            List<String> got = new ArrayList<>();
            try (var c = m.call()) {
                c.iterator().forEachRemaining(e -> got.add(e.toString()));
            }
            assertThat(got).isEqualTo(listed);
        }
        ByteArrayOutputStream a = new ByteArrayOutputStream();
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        hg.archive().setFormat(ArchiveFormat.TAR).setPrefix("p").setOutput(a).call();
        hg.archive().setRevision((NodeId) null).setFormat(ArchiveFormat.TAR).setPrefix("p").setOutput(b).call();
        assertThat(b.toByteArray()).isEqualTo(a.toByteArray());
        // annotate 는 개정이 필수라 setter 를 안 부른 것과 같은 거절이다
        assertThatThrownBy(() -> hg.annotate().setRevision((NodeId) null).setPath("dir/a").call()).isInstanceOf(IllegalArgumentException.class);
        assertThat(hg.copySource().setRevision((NodeId) null).setPath("dir/a").call()).isNull();
    }

    // ---- S11 2절()
    @Test
    void resolveNullInputsAreProgramErrors() {
        assertThatThrownBy(() -> hg.resolve().setHexPrefixOnly(null).call()).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hg.resolve().setSelector(null).call()).isInstanceOf(IllegalArgumentException.class);
    }

    // ---- S13 T-7a: squash 와 graft 의 라벨 거절
    @Test
    void squashAndGraftRefuseLabelsWithLineBreaksOrNul() throws Exception {
        List<String> before = snapshot();
        for (String bad : new String[] {"a\nb", "a\rb", "a\0b"}) {
            for (boolean ours : new boolean[] {true, false}) {
                String lo = ours ? bad : "ours";
                String lt = ours ? "theirs" : bad;
                assertThatThrownBy(() -> hg.squash().setP1(left).setP2(right).setUser(USER).setMessage("m").setDate(WHEN)
                        .setMarkerLabels(lo, lt).call()).isInstanceOfSatisfying(HgException.class,
                                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CONFIG));
                assertThatThrownBy(() -> hg.graft().setDestination(left).setSources(List.of(right)).setUser(USER).setDate(WHEN)
                        .setMarkerLabels(lo, lt).call()).isInstanceOfSatisfying(HgException.class,
                                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CONFIG));
            }
        }
        assertThat(snapshot()).isEqualTo(before);
    }

    // ---- S11 H-7b: 트리와 diff 경로 필터의 경로 모양
    @Test
    void treeFolderAndDiffPathFilterNormalizeThePath() throws Exception {
        for (String none : new String[] {"nosuch", "DIR", " dir", "dir ", "/dir", "dir/..", "a\0"}) {
            try (var d = hg.diff().setFrom(base).setTo(left).setPaths(List.of(none)).call()) {
                assertThat(d.iterator().hasNext()).as("diff [" + none + "]").isFalse();
            }
        }
        // S11 H-7b(277회차): `.` 조각, 겹친 `/`, 끝의 `/` 는 정리해 읽는다(diff 필터와 트리도 같다)
        for (String same : new String[] {"dir/a/", "dir//a", "./dir", "dir/."}) {
            try (var d = hg.diff().setFrom(base).setTo(left).setPaths(List.of(same)).call()) {
                assertThat(d.iterator().hasNext()).as("diff [" + same + "]").isTrue();
            }
        }
        for (String shape : new String[] {"/dir", "/", "dir/..", "a\0"}) {
            Throwable u = catchThrowable(() -> {
                try (var c = hg.tree().setRevision(left).setFolder(shape).call()) {
                    c.iterator().hasNext();
                }
            });
            assertThat(u).as("tree [" + shape + "]").isInstanceOf(HgException.class);
        }
    }

    // ---- R3b3-06: 0 이나 음수 시간 제한과 한도
    @Test
    void zeroOrNegativeTimeoutsAndLimitsAreProgramErrors() {
        for (java.time.Duration d : new java.time.Duration[] {java.time.Duration.ZERO, java.time.Duration.ofSeconds(-1)}) {
            assertThatThrownBy(() -> hg.bookmark().setTimeout(d)).isInstanceOf(IllegalArgumentException.class);
        }
        for (long v : new long[] {0, -1}) {
            assertThatThrownBy(() -> io.github.search5.hg4j.HgLimits.builder().lfsBatchVerifyMaxBytes(v).build())
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    // ---- 목록을 만드는 명령의 힙 부족은 RESOURCE
    @Test
    void listingCommandsEndWithAResourceErrorWhenTheHeapRunsOut() throws Exception {
        HeapInjection.at = "read.tags"::equals;
        resource(catchThrowable(() -> hg.tags().call()));
        HeapInjection.at = "read.branches"::equals;
        resource(catchThrowable(() -> hg.branches().call()));
        HeapInjection.at = "read.changesets"::equals;
        resource(catchThrowable(() -> hg.changesets().addNode(base).call()));
        HeapInjection.at = "read.status"::equals;
        resource(catchThrowable(() -> hg.status().setFrom(base).setTo(left).call()));
        HeapInjection.at = null;
        assertThat(hg.branches().call()).isNotEmpty();
    }

    private static void resource(Throwable t) {
        assertThat(t).isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.RESOURCE));
    }

    // ---- S10 쓰기 도중의 힙 부족은 저장소를 바꾸지 않고 잠금과 journal 을 남기지 않는다
    @Test
    void aWriteThatRunsOutOfHeapBeforeCommitLeavesTheRepositoryAsItWas() throws Exception {
        HgHooks oom = HgHooks.builder().onPreTransaction(c -> {
            throw new OutOfMemoryError("injected");
        }).onPrePushkey(c -> {
            throw new OutOfMemoryError("injected");
        }).build();
        List<String> before = snapshot();
        List<Throwable> thrown = new ArrayList<>();
        thrown.add(catchThrowable(() -> hg.bookmark().setName("b").setTarget(left).setHooks(oom).call()));
        thrown.add(catchThrowable(() -> hg.tag().setNames(List.of("v1")).setTarget(left).setUser(USER).setMessage("t").setDate(WHEN)
                .setParent(new ParentSpec.Node(left)).setHooks(oom).call()));
        thrown.add(catchThrowable(() -> hg.commit().setParent(new ParentSpec.Node(left)).setUser(USER).setMessage("m").setDate(WHEN)
                .addChange(new FileChange.Put("z", FileContent.of(new byte[] {1}), null)).setHooks(oom).call()));
        assertThat(thrown).allSatisfy(t -> assertThat(t).isNotNull());
        System.out.println("TQUERY oom " + thrown);
        assertThat(snapshot()).isEqualTo(before);
        assertThat(dir.resolve(".hg/store/journal")).doesNotExist();
        hg.bookmark().setName("b").setTarget(left).call();
        assertThat(hg.bookmarks().call()).hasSize(1);
    }

    // ---- 부모만 읽는 길에서 손상된 dirstate
    @Test
    void aTruncatedDirstateNeverEscapesAsAProgramError() throws Exception {
        Path ds = dir.resolve(".hg/dirstate");
        for (byte[] bad : new byte[][] {new byte[0], new byte[7], new byte[39], new byte[41]}) {
            Files.write(ds, bad);
            Throwable t = catchThrowable(() -> {
                try (Hg h = Hg.open(dir)) {
                    h.resolve().setName(".").call();
                }
            });
            assertThat(t).as("length " + bad.length).satisfiesAnyOf(x -> assertThat(x).isNull(),
                    x -> assertThat(x).isInstanceOfAny(HgLookupException.class, HgRepositoryException.class));
        }
    }

    // ---- 부모 지정의 가장자리 모양은 저장소를 바꾸지 않는 깨끗한 거절
    @Test
    void oddParentSpecsAreRefusedAsLookupsAndWriteNothing() throws Exception {
        List<String> before = snapshot();
        for (ParentSpec p : List.of(new ParentSpec.Rev(-2), new ParentSpec.Rev(3), new ParentSpec.Rev(Long.MAX_VALUE),
                new ParentSpec.Node(NodeId.fromHex("1".repeat(40))), new ParentSpec.Bookmark("tip"), new ParentSpec.Bookmark("."),
                new ParentSpec.Bookmark(base.toHex()), new ParentSpec.Bookmark("0"))) {
            Throwable t = catchThrowable(() -> hg.commit().setParent(p).setUser(USER).setMessage("m").setDate(WHEN)
                    .addChange(new FileChange.Put("z", FileContent.of(new byte[] {1}), null)).call());
            assertThat(t).as(p.toString()).isInstanceOf(HgLookupException.class);
        }
        assertThat(snapshot()).isEqualTo(before);
    }
}
