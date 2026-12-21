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
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/** 10401 and 10404 (S01 F-37b): when a real hg pushes over HTTP a censored revision whose base exceeds 8 MiB, the received revision keeps the same censorship marker and parents as the sender's. */
class CensoredLargeBasePushHgTest {
    private static String ok(ContainerFx fx, Path cwd, String... args) throws Exception {
        S06Scenes.Run r = ContainerFx.hg(S06Scenes.HG, fx.dir, cwd, args);
        assertThat(r.code()).as(String.join(" ", args) + "\n" + r.out() + r.err()).isZero();
        return r.out();
    }

    private static String history(ContainerFx fx, Path repo) throws Exception {
        S06Scenes.Run r = S06Scenes.hg(S06Scenes.HG, fx.dir, null,
                List.of("-R", repo.toString(), "log", "--debug", "-T", "{rev}:{node} {p1node} {p2node}\n"), 300);
        S06Scenes.Run index = S06Scenes.hg(S06Scenes.HG, fx.dir, null,
                List.of("-R", repo.toString(), "debugindex", "--debug", "-T", "{rev} {node} {p1node} {p2node}\n", "f"), 300);
        assertThat(index.code()).as(index.err()).isZero();
        return r.out() + index.out();
    }

    @Test
    void aPushedCensoredRevisionOnALargeBaseKeepsItsMarkAndParents() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        try (ContainerFx fx = ContainerFx.empty(new TomcatContainerTest().maker())) {
            Path c = fx.dir.resolve("client");
            String r = c.toString();
            ok(fx, fx.dir, "init", r);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 9000; i++) {
                sb.append(String.format("%08d ", i)).append("x".repeat(1000)).append('\n');
            }
            Files.writeString(c.resolve("f"), sb);
            ok(fx, c, "-R", r, "commit", "-qAm", "0", "-d", "0 0");
            for (int i = 1; i <= 2; i++) {
                Files.writeString(c.resolve("f"), sb.append("more ").append(i).append('\n'));
                ok(fx, c, "-R", r, "commit", "-qm", "" + i, "-d", "0 0");
            }
            ok(fx, c, "-R", r, "--config", "extensions.censor=", "censor", "-q", "-r", "1", "-t", "why", "f");
            ok(fx, c, "-R", r, "--config", "censor.policy=ignore", "push", fx.url("alice"));

            assertThat(history(fx, fx.repo)).isEqualTo(history(fx, c));
            S06Scenes.Run v = S06Scenes.hg(S06Scenes.HG, fx.dir, null, List.of("-R", fx.repo.toString(), "verify"), 300);
            assertThat(v.out() + v.err()).contains("f@1: censored file data").doesNotContain("integrity check failed");
            assertThat(fx.app.failures).isEmpty();
        }
    }
}
