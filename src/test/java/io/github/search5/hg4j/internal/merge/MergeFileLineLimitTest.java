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
import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S13 M-5 (lines): when the text with the most lines among the three line merge inputs exceeds {@code HgLimits.mergeFileMaxLines} the result is {@code toolarge} (N1). Tested by lowering the limit with small files (all three texts have 10 lines). */
class MergeFileLineLimitTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);
    /** The number of lines of a line merge input in which all three texts have 10 lines (100 bytes). */
    private static final int LINES = 10;

    private static OpenOptions options(HgLimits limits) {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).limits(limits).build());
    }

    private static FileContent text(char first, char last) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 10; i++) {
            sb.append(i == 0 ? first : i == 9 ? last : 'm').append("aaaaaaaa\n");
        }
        return FileContent.of(sb.toString().getBytes());
    }

    private static String commit(Hg hg, ParentSpec parent, String msg, FileContent c) throws Exception {
        return hg.commit().setParent(parent).setUser(USER).setMessage(msg).setDate(WHEN)
                .addChange(new FileChange.Put("a.txt", c, null)).call().node().toHex();
    }

    private interface Body {
        void run(Hg hg, Path repoDir, NodeId ours, NodeId theirs) throws Throwable;
    }

    private static void scene(HgLimits limits, Body body) throws Throwable {
        Path work = SafeFiles.newTempDir("mfl");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options(limits)).call()) {
            String base = commit(hg, new ParentSpec.Root(), "base", text('b', 'b'));
            String ours = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "ours", text('o', 'b'));
            String theirs = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "theirs", text('b', 't'));
            body.run(hg, work.resolve("r"), NodeId.fromHex(ours), NodeId.fromHex(theirs));
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static void scene(long maxLines, Body body) throws Throwable {
        scene(HgLimits.builder().mergeFileMaxLines(maxLines).build(), body);
    }

    private static void tooLarge(ThrowingCallable c) {
        assertThatThrownBy(c).isInstanceOfSatisfying(HgLimitException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.TOO_LARGE));
    }

    /** Different entry points (merge preview and execution, squash, graft, tree test) apply the same limit. */
    private static void all(Hg hg, NodeId o, NodeId t, boolean expectLarge) throws Throwable {
        List<ThrowingCallable> calls = List.of(
                () -> hg.merge().setP1(o).setP2(t).setUser(USER).setMessage("m").setDate(WHEN).setDryRun(true).call(),
                () -> hg.squash().setP1(o).setP2(t).setUser(USER).setMessage("m").setDate(WHEN).setDryRun(true).call(),
                () -> hg.graft().setDestination(o).setSources(List.of(t)).setDryRun(true).call(),
                () -> hg.treeMerge().setOurs(o).setTheirs(t).call(),
                () -> hg.merge().setP1(o).setP2(t).setUser(USER).setMessage("m").setDate(WHEN).call());
        for (ThrowingCallable c : calls) {
            if (expectLarge) {
                tooLarge(c);
            } else {
                c.call();
            }
        }
    }

    @Test
    void 한도보다_줄이_하나_많은_글의_병합은_모든_진입점에서_toolarge_이다() throws Throwable {
        scene(LINES - 1, (hg, dir, o, t) -> all(hg, o, t, true));
    }

    @Test
    void 정확히_한도_줄_수인_글은_모든_진입점에서_병합된다() throws Throwable {
        scene(LINES, (hg, dir, o, t) -> all(hg, o, t, false));
    }

    /** The streaming path (big files) gives the same result as the array path: the fingerprint counts the lines. */
    @Test
    void 흘려_읽는_길도_같은_줄_수로_판정한다() throws Throwable {
        long saved = Files.streamMin;
        Files.streamMin = 0;
        try {
            scene(LINES - 1, (hg, dir, o, t) -> all(hg, o, t, true));
            scene(LINES, (hg, dir, o, t) -> all(hg, o, t, false));
        } finally {
            Files.streamMin = saved;
        }
    }

    @Test
    void 끝에_개행이_없는_마지막_줄도_센다() throws Throwable {
        Path work = SafeFiles.newTempDir("mfl2");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options(HgLimits.builder().mergeFileMaxLines(3).build())).call()) {
            String base = commit(hg, new ParentSpec.Root(), "base", FileContent.of("a\nb\nc".getBytes()));
            String ours = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "ours", FileContent.of("A\nb\nc".getBytes()));
            String theirs = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "theirs", FileContent.of("a\nb\nC".getBytes()));
            all(hg, NodeId.fromHex(ours), NodeId.fromHex(theirs), false);
        } finally {
            SafeFiles.deleteTree(work);
        }
        work = SafeFiles.newTempDir("mfl3");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options(HgLimits.builder().mergeFileMaxLines(2).build())).call()) {
            String base = commit(hg, new ParentSpec.Root(), "base", FileContent.of("a\nb\nc".getBytes()));
            String ours = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "ours", FileContent.of("A\nb\nc".getBytes()));
            String theirs = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "theirs", FileContent.of("a\nb\nC".getBytes()));
            all(hg, NodeId.fromHex(ours), NodeId.fromHex(theirs), true);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** A file with a NUL is not line merge input (F-6, binary conflict), so the line count limit does not apply. */
    @Test
    void 이진_파일은_줄_수_상한과_무관하다() throws Throwable {
        Path work = SafeFiles.newTempDir("mfl4");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options(HgLimits.builder().mergeFileMaxLines(1).build())).call()) {
            String base = commit(hg, new ParentSpec.Root(), "base", FileContent.of("a\n\0\nb\n".getBytes()));
            String ours = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "ours", FileContent.of("A\n\0\nb\n".getBytes()));
            String theirs = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "theirs", FileContent.of("a\n\0\nB\n".getBytes()));
            assertThat(hg.merge().setP1(NodeId.fromHex(ours)).setP2(NodeId.fromHex(theirs)).setUser(USER).setMessage("m").setDate(WHEN)
                    .setDryRun(true).call()).isNotNull();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 거절은_저장소를_쓰지_않는다() throws Throwable {
        scene(LINES - 1, (hg, dir, o, t) -> {
            String before = MergePublicApiTest.snapshot(dir);
            tooLarge(() -> hg.merge().setP1(o).setP2(t).setUser(USER).setMessage("m").setDate(WHEN).call());
            assertThat(MergePublicApiTest.snapshot(dir)).isEqualTo(before);
        });
    }

    @Test
    void 빌더는_0과_음수를_거절하고_기본값은_8Mi_줄이다() {
        assertThatThrownBy(() -> HgLimits.builder().mergeFileMaxLines(0).build()).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HgLimits.builder().mergeFileMaxLines(-1).build()).isInstanceOf(IllegalArgumentException.class);
        assertThat(HgLimits.builder().mergeFileMaxLines(1).build().mergeFileMaxLines()).isEqualTo(1);
        assertThat(HgLimits.builder().build().mergeFileMaxLines()).isEqualTo(8L << 20);
    }
}
