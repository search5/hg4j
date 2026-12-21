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
package io.github.search5.hg4j.internal.wire;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.query.OpenRepo;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** Timing of the secret-object decision on a large repository. {@code statlfile} inside {@code batch} scans only once per request. */
@Tag("measure")
class SecretObjectsCostMeasureTest {
    private static long millis(WireServer server, WireRequest request) throws Exception {
        long t0 = System.nanoTime();
        WireResponse r = server.execute(request);
        r.writeTo(new ByteArrayOutputStream());
        r.close();
        return (System.nanoTime() - t0) / 1_000_000L;
    }

    @Test
    void aBatchOfStatlfileWalksTheSecretHistoryOnce() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        Path dir = SafeFiles.newTempDir("seccost-");
        try {
            Path r = dir.resolve("r");
            assertThat(TestHg.run(dir, "init", r.toString()).rc()).isZero();
            assertThat(TestHg.run(r, "debugbuilddag", "-o", "+5000").rc()).isZero();
            assertThat(TestHg.run(r, "phase", "--secret", "--force", "-r", "all()").rc()).isZero();
            Files.writeString(r.resolve(".hg/requires"), "largefiles\n", StandardOpenOption.APPEND);
            OpenRepo open = OpenRepo.open(r, HgEnvironment.builder().build());
            WireServer server = new WireServer(open, io.github.search5.hg4j.internal.serve.WireSetup.options(open, false,
                    io.github.search5.hg4j.server.LfsServing.ENABLED));
            String sha = "1".repeat(40);
            long one = millis(server, WireRequest.of("statlfile", WireRequest.Transport.HTTP)
                    .arg("sha", sha.getBytes(StandardCharsets.US_ASCII)));
            String cmds = ("statlfile sha=" + sha + ";").repeat(99) + "statlfile sha=" + sha;
            long hundred = millis(server, WireRequest.of("batch", WireRequest.Transport.HTTP)
                    .arg("cmds", cmds.getBytes(StandardCharsets.US_ASCII)));
            System.out.println("secret changesets 5000: one statlfile " + one + " ms, batch of 100 " + hundred + " ms");
            assertThat(hundred).isLessThan(Math.max(5 * one, 3_000));
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
