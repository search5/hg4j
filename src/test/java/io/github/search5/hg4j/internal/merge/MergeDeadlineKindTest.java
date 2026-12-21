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
import io.github.search5.hg4j.HgProgressMonitor;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * 병합 계열(merge, squash, graft, treeMerge)의 마감(setTimeout)이 지나면 {@code TIMEOUT}, 감시자가 취소하면 {@code CANCELLED}
 * ({@code CancellableCommand} 의 계약). 둘 다 저장소를 쓰지 않는다.
 */
class MergeDeadlineKindTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);
    /** 세 글이 모두 10줄(100바이트)인 줄 병합 입력의 줄 수({@code text} 가 만드는 줄 수와 같다). */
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

    private static void scene(Body body) throws Throwable {
        Path work = SafeFiles.newTempDir("mdk");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options(HgLimits.builder().build())).call()) {
            String base = commit(hg, new ParentSpec.Root(), "base", text('b', 'b'));
            String ours = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "ours", text('o', 'b'));
            String theirs = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "theirs", text('b', 't'));
            body.run(hg, work.resolve("r"), NodeId.fromHex(ours), NodeId.fromHex(theirs));
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static void kind(ThrowingCallable c, HgErrorKind expected) {
        assertThatThrownBy(c).isInstanceOfSatisfying(HgCancelledException.class, e -> assertThat(e.kind()).isEqualTo(expected));
    }

    private static final HgProgressMonitor CANCEL = new HgProgressMonitor() {
        @Override
        public void beginTask(String title, long totalWork) {}

        @Override
        public void update(long completed) {}

        @Override
        public void endTask() {}

        @Override
        public boolean isCancelled() {
            return true;
        }
    };

    @Test
    void 마감이_지난_병합_계열은_TIMEOUT_이고_저장소를_쓰지_않는다() throws Throwable {
        scene((hg, dir, o, t) -> {
            String before = MergePublicApiTest.snapshot(dir);
            Duration d = Duration.ofNanos(1);
            kind(() -> hg.merge().setP1(o).setP2(t).setUser(USER).setMessage("m").setDate(WHEN).setTimeout(d).call(), HgErrorKind.TIMEOUT);
            kind(() -> hg.merge().setP1(o).setP2(t).setUser(USER).setMessage("m").setDate(WHEN).setDryRun(true).setTimeout(d).call(),
                    HgErrorKind.TIMEOUT);
            kind(() -> hg.squash().setP1(o).setP2(t).setUser(USER).setMessage("m").setDate(WHEN).setTimeout(d).call(), HgErrorKind.TIMEOUT);
            kind(() -> hg.graft().setDestination(o).setSources(List.of(t)).setTimeout(d).call(), HgErrorKind.TIMEOUT);
            kind(() -> hg.treeMerge().setOurs(o).setTheirs(t).setTimeout(d).call(), HgErrorKind.TIMEOUT);
            assertThat(MergePublicApiTest.snapshot(dir)).isEqualTo(before);
        });
    }

    @Test
    void 감시자가_취소한_병합_계열은_CANCELLED_이다() throws Throwable {
        scene((hg, dir, o, t) -> {
            String before = MergePublicApiTest.snapshot(dir);
            kind(() -> hg.merge().setP1(o).setP2(t).setUser(USER).setMessage("m").setDate(WHEN).setProgressMonitor(CANCEL).call(),
                    HgErrorKind.CANCELLED);
            kind(() -> hg.squash().setP1(o).setP2(t).setUser(USER).setMessage("m").setDate(WHEN).setProgressMonitor(CANCEL).call(),
                    HgErrorKind.CANCELLED);
            kind(() -> hg.graft().setDestination(o).setSources(List.of(t)).setProgressMonitor(CANCEL).call(), HgErrorKind.CANCELLED);
            kind(() -> hg.treeMerge().setOurs(o).setTheirs(t).setProgressMonitor(CANCEL).call(), HgErrorKind.CANCELLED);
            assertThat(MergePublicApiTest.snapshot(dir)).isEqualTo(before);
        });
    }
}
