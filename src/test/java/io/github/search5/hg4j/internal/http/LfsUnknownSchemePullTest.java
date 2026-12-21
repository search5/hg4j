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
package io.github.search5.hg4j.internal.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S09 L-50, L-64: during a whole pull an unknown {@code lfs.url} scheme is a CONFIG error and the receiving repository stays unchanged. */
class LfsUnknownSchemePullTest {
    @Test
    void theWholePullFailsAndNothingIsApplied() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("lfsscheme");
        try (S09Fx fx = S09Fx.start("lfs", S09Support.LFS_RC)) {
            assertThat(TestHg.run(work, "init", "dst").rc()).isZero();
            Path dst = work.resolve("dst");
            Files.writeString(dst.resolve(".hg/hgrc"), "[extensions]\nlfs=\n[lfs]\nurl=ftp://x/y\n");
            OpenOptions o = OpenOptions.defaults().environment(HgEnvironment.builder()
                    .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                    .addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build());
            try (Hg hg = Hg.open(dst, o)) {
                Throwable t = catchThrowable(() -> hg.pull().setSource("http://127.0.0.1:" + fx.port() + "/").call());
                assertThat(t).isInstanceOfSatisfying(HgRepositoryException.class,
                        e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CONFIG)).hasMessageContaining("unknown url scheme: ftp");
            }
            assertThat(Files.exists(dst.resolve(".hg/store/00changelog.i"))).isFalse();
            assertThat(Files.exists(dst.resolve(".hg/store/journal"))).isFalse();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
