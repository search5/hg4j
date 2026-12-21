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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.transport.BundleSpec;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * stream 묶음의 secret 판정은 저장소 잠금 안에서 한다. 다른 프로세스가 잠금을 쥔 채 secret changeset 을 넣는 중에
 * 시작한 만들기는 그 changeset 을 보고 거절한다.
 */
@Tag("serial")
class StreamSecretRaceTest {

    private static void hg(Path dir, String... args) throws Exception {
        TestHg.Out o = TestHg.run(dir, args);
        assertThat(o.rc()).as(o.out()).isZero();
    }

    @Test
    void aSecretCommitThatHoldsTheLockIsSeenByTheStreamBundle() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("streamrace");
        try {
            hg(work, "init", "r");
            Path repo = work.resolve("r");
            Files.writeString(repo.resolve("a"), "a\n");
            hg(repo, "ci", "-qAm", "one", "-d", "0 0");
            Files.writeString(repo.resolve("b"), "b\n");
            hg(repo, "add", "-q", "b");
            Path mark = work.resolve("mark");
            Path go = work.resolve("go");
            // 훅은 changeset 을 쓴 뒤 잠금을 쥔 채 go 를 기다린다(최대 30초)
            String hold = "touch " + mark + "; for i in $(seq 1 600); do [ -e " + go + " ] && exit 0; sleep 0.05; done; exit 1";
            CompletableFuture<Integer> commit = CompletableFuture.supplyAsync(() -> {
                try {
                    return TestHg.run(repo, "--config", "hooks.pretxnclose=" + hold, "commit", "--secret", "-qm", "two", "-d", "0 0").rc();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            for (int i = 0; i < 600 && !Files.exists(mark); i++) {
                Thread.sleep(50);
            }
            assertThat(mark).exists();
            Path out = work.resolve("s.hg");
            CompletableFuture<HgErrorKind> bundle = CompletableFuture.supplyAsync(() -> {
                try (Hg h = Hg.open(repo)) {
                    h.bundle().setOutput(out).setSpec(BundleSpec.parse("none-v2;stream=v2")).setAll(true).call();
                    return null;
                } catch (HgException e) {
                    return e.kind();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            Thread.sleep(1500);
            Files.createFile(go);
            assertThat(commit.get(60, TimeUnit.SECONDS)).isZero();
            assertThat(bundle.get(60, TimeUnit.SECONDS)).isEqualTo(HgErrorKind.SECRET);
            assertThat(out).doesNotExist();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
