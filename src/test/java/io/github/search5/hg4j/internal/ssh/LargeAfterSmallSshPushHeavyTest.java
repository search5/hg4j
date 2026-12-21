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
package io.github.search5.hg4j.internal.ssh;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.http.ServerFixture;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Receiving path of an SSH push: a bundle holding a small first revision of a new file followed by two revisions over
 * 32 MiB is received through SSH {@code unbundle}; real hg's {@code verify} must then read the repository and the
 * content of the last revision must match.
 */
@Tag("heavy")
class LargeAfterSmallSshPushHeavyTest {
    private static void ok(Path cwd, String... args) throws Exception {
        TestHg.Out o = TestHg.run(cwd, args);
        assertThat(o.rc()).as(String.join(" ", args) + "\n" + o.out()).isZero();
    }

    private static InputStream text(String s) {
        return new ByteArrayInputStream(s.getBytes(StandardCharsets.ISO_8859_1));
    }

    @Test
    void sshPushOfSmallThenLargeRevisionsOfANewFileLeavesAVerifiableRepository() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("lasssh");
        try (ServerFixture fx = ServerFixture.of("W1-linear", ServerFixture.BASE_RC)) {
            Path c = dir.resolve("client");
            ok(dir, "init", c.toString());
            byte[] big = new byte[33 << 20];
            new Random(7).nextBytes(big);
            big[0] = 'r';
            Files.writeString(c.resolve("f"), "small\n");
            ok(c, "commit", "-qAm", "one", "-d", "0 0");
            Files.write(c.resolve("f"), big);
            ok(c, "commit", "-qm", "two", "-d", "1 0");
            big[big.length / 2]++;
            Files.write(c.resolve("f"), big);
            ok(c, "commit", "-qm", "three", "-d", "2 0");
            Path bundle = dir.resolve("all.hg");
            ok(c, "bundle", "-q", "-a", "-t", "none-v1", bundle.toString());
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            try (InputStream body = Files.newInputStream(bundle)) {
                InputStream in = new SequenceInputStream(java.util.Collections.enumeration(java.util.List.of(
                        text("unbundle\nheads 10\n666f726365" + Files.size(bundle) + "\n"), body, text("0\n"))));
                HgSshServer.builder(fx.hg, HgServerPolicy.defaults()).build().handle(in, out, err, false);
            }
            assertThat(out.toString(StandardCharsets.ISO_8859_1)).as(err.toString(StandardCharsets.UTF_8)).startsWith("0\n0\n");
            assertThat(err.toString(StandardCharsets.UTF_8)).doesNotContain("abort");
            Path repo = fx.repo;
            ProcessBuilder pb = new ProcessBuilder("/usr/bin/hg", "-R", repo.toString(), "cat", "-r", "tip", "-o",
                    dir.resolve("got").toString(), repo.resolve("f").toString()).redirectErrorStream(true);
            pb.environment().put("HGRCPATH", "/dev/null");
            Process p = pb.start();
            String o = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(p.waitFor()).as(o + err.toString(StandardCharsets.UTF_8)).isZero();
            assertThat(Files.mismatch(dir.resolve("got"), c.resolve("f"))).isEqualTo(-1);
            TestHg.Out v = TestHg.run(repo, "verify", "-q");
            assertThat(v.rc()).as(v.out()).isZero();
            assertThat(v.out()).doesNotContain("broken");
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
