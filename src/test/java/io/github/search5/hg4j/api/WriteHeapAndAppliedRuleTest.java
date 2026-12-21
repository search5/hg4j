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
import static org.assertj.core.api.Assertions.catchThrowable;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.query.HeapInjection;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * commit, tag, bookmark, phase 의 힙 부족은 반영 전이면 {@code RESOURCE} 로 끝나고 저장소는 그대로이며,
 * 반영(트랜잭션 닫기) 뒤의 힙 부족은 성공을 실패로 바꾸지 않는다(반영 뒤 시험은 commit, tag, bookmark 만 본다). 주입 자리는 JVM 전체의 값이라 직렬이다.
 */
@Tag("serial")
class WriteHeapAndAppliedRuleTest {
    @AfterEach
    void clear() {
        HeapInjection.at = null;
    }

    private static CommitCommand commit(Hg hg, ParentSpec parent, String name) {
        return hg.commit().setParent(parent).setUser(new HgUser("a <a@b>")).setMessage(name)
                .setDate(Instant.EPOCH.atOffset(ZoneOffset.UTC))
                .addChange(new FileChange.Put(name, FileContent.of(new byte[] {'a', '\n'}), null));
    }

    private static String log(Path repo) throws Exception {
        return TestHg.run(repo, "log", "-T", "{rev} ").out().trim();
    }

    private static void resource(Throwable t) {
        assertThat(t).isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.RESOURCE));
    }

    @Test
    void beforeTheCommitPointTheCommandEndsWithResource() throws Exception {
        Path dir = SafeFiles.newTempDir("wheap-");
        try {
            Hg.init().setDirectory(dir.resolve("r")).call().close();
            try (Hg hg = Hg.open(dir.resolve("r"))) {
                var base = commit(hg, new ParentSpec.Root(), "base").call().node();
                HeapInjection.at = "txn.commit"::equals;
                resource(catchThrowable(() -> commit(hg, new ParentSpec.Node(base), "two").call()));
                resource(catchThrowable(() -> hg.tag().setParent(new ParentSpec.Node(base)).setUser(new HgUser("a <a@b>"))
                        .setMessage("t").setNames(List.of("v1")).setTarget(base).call()));
                resource(catchThrowable(() -> hg.bookmark().setName("m").setTarget(base).call()));
                resource(catchThrowable(() -> hg.phase().setRevisions(List.of(base)).setPhase(io.github.search5.hg4j.Phase.PUBLIC).call()));
                HeapInjection.at = null;
                assertThat(log(dir.resolve("r"))).isEqualTo("0");
                assertThat(TestHg.run(dir.resolve("r"), "bookmarks", "-q").out()).isEmpty();
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void afterTheCommitPointTheResultIsStillSuccess() throws Exception {
        Path dir = SafeFiles.newTempDir("wapplied-");
        try {
            Hg.init().setDirectory(dir.resolve("r")).call().close();
            try (Hg hg = Hg.open(dir.resolve("r"))) {
                var base = commit(hg, new ParentSpec.Root(), "base").call().node();
                for (String at : List.of("txn.postclose", "write.committed")) {
                    HeapInjection.at = at::equals;
                    base = commit(hg, new ParentSpec.Node(base), at).call().node();
                    base = hg.tag().setParent(new ParentSpec.Node(base)).setUser(new HgUser("a <a@b>")).setMessage("t")
                            .setNames(List.of("v-" + at)).setTarget(base).call().node();
                    hg.bookmark().setName("m-" + at).setTarget(base).call();
                }
                HeapInjection.at = null;
                assertThat(log(dir.resolve("r"))).isEqualTo("4 3 2 1 0");
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void aFailureToUpdateTheActiveBookmarkAfterTheCommitPointIsNotAFailure() throws Exception {
        Path dir = SafeFiles.newTempDir("wcurrent-");
        try {
            Hg.init().setDirectory(dir.resolve("r")).call().close();
            try (Hg hg = Hg.open(dir.resolve("r"))) {
                var base = commit(hg, new ParentSpec.Root(), "base").call().node();
                // 트랜잭션 밖의 파일(B-39)을 읽을 수 없게 만든다
                java.nio.file.Files.createDirectory(dir.resolve("r/.hg/bookmarks.current"));
                hg.bookmark().setName("m").setTarget(base).call();
                java.nio.file.Files.delete(dir.resolve("r/.hg/bookmarks.current"));
                assertThat(TestHg.run(dir.resolve("r"), "bookmarks", "-q").out().trim()).isEqualTo("m");
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
