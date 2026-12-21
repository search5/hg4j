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

import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import io.github.search5.hg4j.internal.TestHg;
import vectors.SafeFiles;

/** An {@code hg serve} started by a test does not outlive the test JVM, even if it dies without calling close. */
class HgServeLifetimeTest {
    @Test
    void theServerExitsWhenThePipeFromTheTestJvmCloses() throws Exception {
        assumeTrue(TestHg.available(), "hg 가 없다");
        Path work = SafeFiles.newTempDir("hgserve-life-");
        assertThat(TestHg.run(work, "init", work.resolve("r").toString()).rc()).isZero();
        try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(work, work.resolve("r"), List.of())) {
            List<ProcessHandle> tree = new java.util.ArrayList<>(serve.process().descendants().toList());
            tree.add(serve.process().toHandle());
            serve.process().getOutputStream().close(); // what the operating system does when the JVM dies
            assertThat(serve.process().waitFor(20, TimeUnit.SECONDS)).as("서버가 끝난다").isTrue();
            for (ProcessHandle h : tree) {
                h.onExit().get(20, TimeUnit.SECONDS);
            }
            try (Socket s = new Socket()) {
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> s.connect(new InetSocketAddress("127.0.0.1", serve.port), 2000))
                        .isInstanceOf(java.io.IOException.class);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
