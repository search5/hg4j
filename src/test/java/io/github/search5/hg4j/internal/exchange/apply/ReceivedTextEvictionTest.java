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
package io.github.search5.hg4j.internal.exchange.apply;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.query.OpenRepo;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * manifest 검사 비용을 재다 찾은 결함: 받는 글의 메모리 캐시가 차서 밀려난 개정이 뒤 개정의 delta 바탕(sparse-revlog 의
 * snapshot)이 되면, inline revlog 가 요청 도중 분리된 뒤에는 저장소의 옛 색인에 그 개정이 없어 정상 번들이 "unknown delta base" 로
 * 거절되었다. 캐시를 작게 줄여 같은 모양을 빠르게 만든다.
 */
@Tag("slow")
class ReceivedTextEvictionTest {
    @Test
    void textsEvictedFromTheCacheStillServeAsDeltaBases() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("evict-");
        try {
            Path src = dir.resolve("src");
            assertThat(TestHg.run(dir, "init", src.toString()).rc()).isZero();
            assertThat(TestHg.run(src, "-R", src.toString(), "debugbuilddag", "-n", "+3500").rc()).isZero();
            Path bundle = dir.resolve("b.hg");
            assertThat(TestHg.run(src, "-R", src.toString(), "bundle", "-q", "--base", "null", "--type", "none-v2", bundle.toString()).rc())
                    .isZero();
            for (long cache : new long[] {1 << 20, 32L << 20}) {
                Path dest = dir.resolve("dest" + cache);
                assertThat(TestHg.run(dir, "init", dest.toString()).rc()).isZero();
                OpenRepo open = OpenRepo.open(dest, HgEnvironment.builder().build());
                ApplyJob job = new ApplyJob(open, bundle);
                job.textCacheBytes = cache;
                ChangeApplier.apply(job);
                open.invalidateState();
                assertThat(TestHg.run(dir, "-R", dest.toString(), "verify", "-q").rc()).as("verify, 캐시 " + cache).isZero();
                assertThat(TestHg.run(dir, "-R", dest.toString(), "log", "-r", "tip", "-T", "{rev}").out().trim()).isEqualTo("3499");
                try (var s = Files.list(dest.resolve(".hg"))) {
                    assertThat(s.filter(p -> p.getFileName().toString().startsWith("recv-")).count()).as("임시 파일이 남지 않음").isZero();
                }
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
