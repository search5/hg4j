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

import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.model.DiffSummary;
import io.github.search5.hg4j.model.FileDiff;
import io.github.search5.hg4j.query.DiffBody;
import io.github.search5.hg4j.query.DiffLimitKind;
import io.github.search5.hg4j.query.DiffLimits;
import io.github.search5.hg4j.query.Hunk;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import vectors.Vectors;

/**
 * diff 의 결과 크기와 요청 합계 상한(S11 diff.md DF-32 (라), (마), D-19): 넘은 파일은 "너무 큼"(결과 크기, 결과 줄 수)으로, 요청 합계를
 * 넘은 뒤의 파일은 읽지 않고 "건너뜀"으로 답하고 계속한다(오류가 아니다).
 */
class S11DiffResultLimitsTest {
    private static Hg hg;
    private static NodeId a;
    private static NodeId b;

    @BeforeAll
    static void open() throws Exception {
        Path dir = Vectors.bundle("S11", "diff-repos.tar.xz").master().resolve("dfmix");
        hg = Hg.open(dir);
        a = hg.resolve().setName("1af77d17016a88dc68f983fe72328849b7d5e277").call();
        b = hg.resolve().setName("b6904e768de4bcb2514813b2cc075177d45adb7f").call();
    }

    @AfterAll
    static void close() {
        hg.close();
    }

    private record Run(List<FileDiff> files, DiffSummary summary) {}

    private static Run run(DiffLimits limits) throws Exception {
        List<FileDiff> out = new ArrayList<>();
        try (var stream = hg.diff().setFrom(a).setTo(b).setLimits(limits).call()) {
            for (FileDiff f : stream) {
                out.add(f);
            }
            return new Run(out, stream.summary());
        }
    }

    private static long lines(DiffBody.Text t) {
        return t.hunks().stream().mapToLong(h -> h.lines().size()).sum();
    }

    private static long bytes(DiffBody.Text t) {
        long n = 0;
        for (Hunk h : t.hunks()) {
            for (var l : h.lines()) {
                n += l.content().length;
            }
        }
        return n;
    }

    private static List<DiffBody.Text> texts(Run r) {
        return r.files().stream().map(FileDiff::body).filter(x -> x instanceof DiffBody.Text t && !t.hunks().isEmpty())
                .map(x -> (DiffBody.Text) x).toList();
    }

    /** S11 D-24(DF-32 바): 파일 수 상한에서 항목 만들기를 멈추고 흐름 끝에 "잘림" 을 알린다. */
    @Test
    void theFileCountLimitStopsTheStreamAndMarksItTruncated() throws Exception {
        Run base = run(DiffLimits.defaults());
        assertThat(base.summary().truncated()).isFalse();
        Run r = run(DiffLimits.builder().fileCountMax(2L).build());
        assertThat(r.files()).extracting(FileDiff::path).containsExactlyElementsOf(base.files().stream().limit(2).map(FileDiff::path).toList());
        assertThat(r.summary().truncated()).isTrue();
        assertThat(r.summary().files()).isEqualTo(2);
        assertThat(run(DiffLimits.builder().fileCountMax((long) base.files().size()).build()).summary().truncated()).isFalse();
    }

    @Test
    void resultMaxBytesTurnsAnOversizedFileIntoTooLargeAndContinues() throws Exception {
        Run base = run(DiffLimits.defaults());
        assertThat(texts(base)).hasSizeGreaterThan(1);
        long limit = texts(base).stream().mapToLong(S11DiffResultLimitsTest::bytes).min().getAsLong();
        long max = texts(base).stream().mapToLong(S11DiffResultLimitsTest::bytes).max().getAsLong();
        assertThat(max).isGreaterThan(limit);
        Run r = run(DiffLimits.builder().resultMaxBytes(limit).build());
        assertThat(r.files()).hasSameSizeAs(base.files());
        assertThat(texts(r)).allSatisfy(t -> assertThat(bytes(t)).isLessThanOrEqualTo(limit));
        List<DiffBody.TooLarge> big = r.files().stream().map(FileDiff::body).filter(x -> x instanceof DiffBody.TooLarge)
                .map(x -> (DiffBody.TooLarge) x).filter(t -> t.limit() == DiffLimitKind.RESULT_BYTES).toList();
        assertThat(big).isNotEmpty().allSatisfy(t -> assertThat(t.limitValue()).isEqualTo(limit));
        assertThat(r.summary().tooLarge()).isEqualTo(base.summary().tooLarge() + big.size());
        assertThat(r.summary().added() + r.summary().removed()).isLessThan(base.summary().added() + base.summary().removed());
    }

    @Test
    void resultMaxLinesTurnsAnOversizedFileIntoTooLarge() throws Exception {
        Run base = run(DiffLimits.defaults());
        long limit = texts(base).stream().mapToLong(S11DiffResultLimitsTest::lines).min().getAsLong();
        assertThat(texts(base).stream().mapToLong(S11DiffResultLimitsTest::lines).max().getAsLong()).isGreaterThan(limit);
        Run r = run(DiffLimits.builder().resultMaxLines(limit).build());
        assertThat(texts(r)).allSatisfy(t -> assertThat(lines(t)).isLessThanOrEqualTo(limit));
        assertThat(r.files().stream().map(FileDiff::body)
                .filter(x -> x instanceof DiffBody.TooLarge t && t.limit() == DiffLimitKind.RESULT_LINES).count()).isPositive();
    }

    @Test
    void requestTotalBytesSkipsTheFilesAfterTheSumIsExceeded() throws Exception {
        Run base = run(DiffLimits.defaults());
        Run r = run(DiffLimits.builder().requestTotalMaxBytes(1L).build());
        // 건너뛴 파일은 내용을 읽지 않아 "변화 없음"으로 빠질 파일도 항목이 된다
        assertThat(r.files().size()).isGreaterThanOrEqualTo(base.files().size());
        int firstSkipped = -1;
        int firstText = -1;
        for (int i = 0; i < r.files().size(); i++) {
            DiffBody body = r.files().get(i).body();
            if (body instanceof DiffBody.Skipped && firstSkipped < 0) {
                firstSkipped = i;
            }
            if (body instanceof DiffBody.Text t && !t.hunks().isEmpty() && firstText < 0) {
                firstText = i;
            }
        }
        assertThat(firstText).isGreaterThanOrEqualTo(0);
        assertThat(firstSkipped).isGreaterThan(firstText);
        for (int i = firstSkipped; i < r.files().size(); i++) {
            assertThat(r.files().get(i).body()).isInstanceOf(DiffBody.Skipped.class);
        }
        assertThat(r.summary().skipped()).isEqualTo(r.files().size() - firstSkipped);
        // 경로와 상태는 그대로 알린다
        assertThat(r.files().get(firstSkipped).path()).isNotBlank();
        assertThat(r.files().get(firstSkipped).status()).isNotNull();
    }

    @Test
    void requestTotalLinesSkipsTheFilesAfterTheSumIsExceededInTheTextFlowToo() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        DiffSummary s = hg.diff().setFrom(a).setTo(b).setLimits(DiffLimits.builder().requestTotalMaxLines(1L).build()).copyTo(out);
        assertThat(s.skipped()).isPositive();
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        hg.diff().setFrom(a).setTo(b).copyTo(all);
        assertThat(out.size()).isLessThan(all.size());
    }

    @Test
    void anOutOfMemoryErrorInOneFileBecomesTooLargeHeapAndTheRequestContinues() throws Exception {
        // DF-33(힙 부족 주입): OutOfMemoryError 가 응용에 나가지 않고 그 파일만 "너무 큼"(HEAP)으로 답하며 나머지는 그대로 계속한다
        Run base = run(DiffLimits.defaults());
        FileDiff victim = base.files().stream().filter(f -> f.body() instanceof DiffBody.Text t && !t.hunks().isEmpty()).findFirst()
                .orElseThrow();
        byte[] victimPath = victim.path().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        io.github.search5.hg4j.internal.query.Differ.testOutOfMemoryAt = p -> java.util.Arrays.equals(p, victimPath);
        try {
            Run r = run(DiffLimits.defaults());
            assertThat(r.files()).hasSameSizeAs(base.files());
            for (int i = 0; i < r.files().size(); i++) {
                FileDiff got = r.files().get(i);
                if (got.path().equals(victim.path())) {
                    assertThat(got.body()).isInstanceOfSatisfying(DiffBody.TooLarge.class, t -> {
                        assertThat(t.limit()).isEqualTo(DiffLimitKind.HEAP);
                        assertThat(t.limitValue()).isZero();
                    });
                } else {
                    assertThat(got.body().getClass()).as(got.path()).isEqualTo(base.files().get(i).body().getClass());
                    if (got.body() instanceof DiffBody.Text t) {
                        DiffBody.Text e = (DiffBody.Text) base.files().get(i).body();
                        assertThat(t.added()).isEqualTo(e.added());
                        assertThat(t.removed()).isEqualTo(e.removed());
                        assertThat(bytes(t)).isEqualTo(bytes(e));
                    }
                }
            }
            assertThat(r.summary().tooLarge()).isEqualTo(base.summary().tooLarge() + 1);
        } finally {
            io.github.search5.hg4j.internal.query.Differ.testOutOfMemoryAt = null;
        }
    }
}
