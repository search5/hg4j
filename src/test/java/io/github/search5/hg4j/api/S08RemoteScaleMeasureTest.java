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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * 수십만 개정 원격 pull 의 정확성 확인(V12; 시간과 메모리는 {@code PullBench} 와 {@code /usr/bin/time} 으로 따로 잰다). 환경 변수
 * {@code V12_BIG_REPO} 가 가리키는 큰 저장소(예: E1 의 M300k)를 복제본({@code .scratch})에 두고 {@code hg serve} 로 받아, 빈 저장소에
 * HTTP pull 한 결과가 실제 hg {@code verify} 를 통과하고 tip 이 같은지 본다. 없으면 건너뛴다. 태그 measure 라 기본 시험에서 빠진다.
 */
@Tag("measure")
class S08RemoteScaleMeasureTest {
    @Test
    void aLargeRepositoryPullsAndVerifies() throws Exception {
        String big = System.getenv("V12_BIG_REPO");
        Assumptions.assumeTrue(big != null && Files.isDirectory(Path.of(big, ".hg")) && TestHg.available());
        Path dir = SafeFiles.newTempDir("v12scale-");
        try {
            String srcTip = TestHg.run(Path.of(big), "log", "-r", "tip", "-T", "{rev}:{node}").out().trim();
            Path dst = dir.resolve("dst");
            assertThat(TestHg.run(dir, "init", dst.toString()).rc()).isZero();
            HgEnvironment env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
            long t0 = System.nanoTime();
            try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(dir, Path.of(big), List.of());
                    Hg h = Hg.open(dst, OpenOptions.defaults().environment(env))) {
                int n = h.pull().setSource("http://127.0.0.1:" + serve.port + "/").call().newNodes().size();
                System.out.println("V12 pulled " + n + " in " + (System.nanoTime() - t0) / 1_000_000 + " ms");
            }
            assertThat(TestHg.run(dst, "log", "-r", "tip", "-T", "{rev}:{node}").out().trim()).isEqualTo(srcTip);
            assertThat(TestHg.run(dir, "-R", dst.toString(), "verify", "-q").rc()).isZero();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
