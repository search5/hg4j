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
 * Correctness check for pulling a repository with hundreds of thousands of revisions over HTTP (V12; time and memory are measured
 * separately with {@code PullBench} and {@code /usr/bin/time}). The large repository named by the environment variable
 * {@code V12_BIG_REPO} (for example the M300k repository of E1) is placed in a working copy ({@code .scratch}) and served with
 * {@code hg serve}; the test pulls it into an empty repository over HTTP and checks that real hg {@code verify} passes and that
 * the tip matches. The test is skipped when the variable is not set. It carries the measure tag, so it is excluded from the
 * default test run.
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
