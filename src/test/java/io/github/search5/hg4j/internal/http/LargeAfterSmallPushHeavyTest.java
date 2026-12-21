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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Push receiving path: a real hg pushes, in one push, a small revision of a new file and two revisions over 32 MiB; the resulting server repository is then read by a real hg
 * with {@code verify}.
 */
@Tag("heavy")
class LargeAfterSmallPushHeavyTest {
    private static void ok(ContainerFx fx, Path cwd, String... args) throws Exception {
        S06Scenes.Run r = ContainerFx.hg(S06Scenes.HG, fx.dir, cwd, args);
        assertThat(r.code()).as(String.join(" ", args) + "\n" + r.out() + r.err()).isZero();
    }

    @Test
    void pushOfSmallThenLargeRevisionsOfANewFileLeavesAVerifiableRepository() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        try (ContainerFx fx = ContainerFx.empty(new TomcatContainerTest().maker())) {
            Path c = fx.dir.resolve("client");
            ok(fx, fx.dir, "init", c.toString());
            byte[] big = new byte[33 << 20];
            new Random(7).nextBytes(big);
            big[0] = 'r';
            Files.writeString(c.resolve("f"), "small\n");
            ok(fx, c, "-R", c.toString(), "commit", "-qAm", "one", "-d", "0 0");
            Files.write(c.resolve("f"), big);
            ok(fx, c, "-R", c.toString(), "commit", "-qm", "two", "-d", "1 0");
            big[big.length / 2]++;
            Files.write(c.resolve("f"), big);
            ok(fx, c, "-R", c.toString(), "commit", "-qm", "three", "-d", "2 0");
            ok(fx, c, "-R", c.toString(), "push", fx.url("alice"));
            S06Scenes.Run v = S06Scenes.hg(S06Scenes.HG, fx.dir, null, List.of("-R", fx.repo.toString(), "verify", "-q"), 300);
            assertThat(v.code()).as(v.out() + v.err()).isZero();
            assertThat(fx.app.failures).isEmpty();
        }
    }
}
