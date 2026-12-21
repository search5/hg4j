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

import io.github.search5.hg4j.internal.TestHg;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * When receiving a push, the check for file revisions that were not part of the push
 * ({@code ReceivedChecks.verifyFileRevisions}) opens the index file directly. Even if the same transaction converts
 * that filelog from inline to split storage (the original index stays untouched until the transaction is published),
 * the check must still find the old revision that the new manifest points at.
 *
 * <p>The input that points back at an old revision: deleting a file and adding it again with identical content yields
 * the same filelog node as the first time, so that revision is not carried in the push.
 */
class SplitFilelogOldRevisionPushTest {
    private static void ok(ContainerFx fx, Path cwd, String... args) throws Exception {
        S06Scenes.Run r = ContainerFx.hg(S06Scenes.HG, fx.dir, cwd, args);
        assertThat(r.code()).as(String.join(" ", args) + "\n" + r.out() + r.err()).isZero();
    }

    @Test
    void aPushThatSplitsAFilelogAndRefersToItsOldRevisionIsAccepted() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        try (ContainerFx fx = ContainerFx.empty(new TomcatContainerTest().maker())) {
            Path c = fx.dir.resolve("client");
            String r = c.toString();
            ok(fx, fx.dir, "init", r);
            Files.writeString(c.resolve("f"), "first\n");
            ok(fx, c, "-R", r, "commit", "-qAm", "one", "-d", "0 0");
            ok(fx, c, "-R", r, "push", fx.url("alice"));
            assertThat(fx.repo.resolve(".hg/store/data/f.d")).doesNotExist();

            byte[] big = new byte[400 * 1024];
            new Random(7).nextBytes(big);
            big[0] = 'r';
            Files.write(c.resolve("f"), big);
            ok(fx, c, "-R", r, "commit", "-qm", "split", "-d", "1 0");
            ok(fx, c, "-R", r, "rm", "f");
            ok(fx, c, "-R", r, "commit", "-qm", "remove", "-d", "2 0");
            Files.writeString(c.resolve("f"), "first\n");
            ok(fx, c, "-R", r, "commit", "-qAm", "again", "-d", "3 0");
            ok(fx, c, "-R", r, "push", fx.url("alice"));

            assertThat(fx.repo.resolve(".hg/store/data/f.d")).exists();
            S06Scenes.Run v = S06Scenes.hg(S06Scenes.HG, fx.dir, null, List.of("-R", fx.repo.toString(), "verify", "-q"), 300);
            assertThat(v.code()).as(v.out() + v.err()).isZero();
            S06Scenes.Run files = S06Scenes.hg(S06Scenes.HG, fx.dir, null,
                    List.of("-R", fx.repo.toString(), "debugindex", "f"), 300);
            assertThat(files.out().lines().count()).as("filelog 개정은 둘(처음 것을 다시 씀)\n" + files.out()).isEqualTo(3);
            assertThat(fx.app.failures).isEmpty();
        }
    }

    // Manifest side (knownText): after the split conversion, the manifest reads a parent that was already in the repository before the conversion
    @Test
    void aPushThatSplitsTheManifestAndBuildsOnAnOldOneIsAccepted() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        try (ContainerFx fx = ContainerFx.empty(new TomcatContainerTest().maker())) {
            Path c = fx.dir.resolve("client");
            String r = c.toString();
            ok(fx, fx.dir, "init", r);
            Files.writeString(c.resolve("f"), "first\n");
            ok(fx, c, "-R", r, "commit", "-qAm", "one", "-d", "0 0");
            ok(fx, c, "-R", r, "push", fx.url("alice"));
            assertThat(fx.repo.resolve(".hg/store/00manifest.d")).doesNotExist();

            for (int i = 0; i < 5000; i++) {
                Files.writeString(c.resolve("many-" + i), i + "\n");
            }
            ok(fx, c, "-R", r, "commit", "-qAm", "many", "-d", "1 0");
            ok(fx, c, "-R", r, "update", "-q", "0");
            Files.writeString(c.resolve("g"), "side\n");
            ok(fx, c, "-R", r, "commit", "-qAm", "side", "-d", "2 0");
            ok(fx, c, "-R", r, "push", "-f", fx.url("alice"));

            assertThat(fx.repo.resolve(".hg/store/00manifest.d")).exists();
            S06Scenes.Run v = S06Scenes.hg(S06Scenes.HG, fx.dir, null, List.of("-R", fx.repo.toString(), "verify", "-q"), 300);
            assertThat(v.code()).as(v.out() + v.err()).isZero();
            assertThat(fx.app.failures).isEmpty();
        }
    }
}
