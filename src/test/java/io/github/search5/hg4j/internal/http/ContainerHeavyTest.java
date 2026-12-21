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
import static org.assertj.core.api.Assumptions.assumeThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Checks that large responses stream instead of accumulating in memory (S06 T-67, section 9; JVM {@code -Xmx256m}): a real hg clones a repository holding one 384 MiB file from a server on real Tomcat, Jetty
 * and MINA SSHD (the server runs inside this test JVM), then pushes a large revision (the file with a line appended), which the server receives and
 * applies; finally the repository is checked with a real {@code hg verify}.
 */
@Tag("heavy")
class ContainerHeavyTest {
    private static final int MIB = 384;

    private static void ok(S06Scenes.Run r, String what) {
        assertThat(r.code()).as(what + "\n" + r.out() + r.err()).isZero();
    }

    /** Clones with {@code -U}, updates, appends a line to the file and commits, then pushes using the given push arguments, and finally verifies the server repository and checks the content size. */
    private static void cloneAndPush(Path dir, Path serverRepo, String cloneUrl, String pushUrl, List<String> extra) throws Exception {
        Path clone = dir.resolve("clone");
        List<String> a = new ArrayList<>(List.of("clone", "-U", cloneUrl, clone.toString()));
        a.addAll(extra);
        ok(ContainerFx.hg(S06Scenes.HG, dir, dir, a.toArray(String[]::new)), "clone");
        ok(ContainerFx.hg(S06Scenes.HG, dir, dir, "-R", clone.toString(), "update", "-q", "tip"), "update");
        Files.writeString(clone.resolve("big"), "one more line at the end\n", StandardCharsets.ISO_8859_1, StandardOpenOption.APPEND);
        ok(ContainerFx.hg(S06Scenes.HG, dir, clone, "-R", clone.toString(), "ci", "-qm", "two", "-d", "1 0"), "commit");
        List<String> p = new ArrayList<>(List.of("-R", clone.toString(), "push", pushUrl));
        p.addAll(extra);
        ok(ContainerFx.hg(S06Scenes.HG, dir, clone, p.toArray(String[]::new)), "push");
        S06Scenes.Run log = S06Scenes.hg(S06Scenes.HG, dir, dir, List.of("-R", serverRepo.toString(), "log", "-T", "{rev}:{phase} "), 120);
        assertThat(log.out().trim()).isEqualTo("1:public 0:public");
        ok(S06Scenes.hg(S06Scenes.HG, dir, dir, List.of("-R", serverRepo.toString(), "verify", "-q"), 900), "서버 저장소 verify");
        Path out = dir.resolve("cat.out");
        ok(S06Scenes.hg(S06Scenes.HG, dir, serverRepo, List.of("cat", "-r", "1", "-o", out.toString(), "big"), 900), "cat");
        assertThat(Files.size(out)).isEqualTo((384L << 20) + "one more line at the end\n".length());
        ok(S06Scenes.hg(S06Scenes.HG, dir, dir, List.of("-R", clone.toString(), "verify", "-q"), 900), "클라이언트 verify");
    }

    private void http(ContainerFx.Maker maker) throws Exception {
        assumeThat(Files.isExecutable(Path.of(S06Scenes.HG))).isTrue();
        try (ContainerFx fx = ContainerFx.big(maker, null, MIB, true)) {
            cloneAndPush(fx.dir, fx.repo, fx.url(), fx.url("alice"), List.of());
            assertThat(fx.app.failures).isEmpty();
        }
    }

    @Test
    void cloneAndPushOfA384MiBFileThroughTomcatWithBoundedHeap() throws Exception {
        http((app, base, limit) -> ContainerHost.tomcat(app, base, limit));
    }

    @Test
    void cloneAndPushOfA384MiBFileThroughJettyWithBoundedHeap() throws Exception {
        http((app, base, limit) -> ContainerHost.jetty(app, limit));
    }

    @Test
    void cloneAndPushOfA384MiBFileThroughMinaSshdWithBoundedHeap() throws Exception {
        assumeThat(Files.isExecutable(Path.of(S06Scenes.HG))).isTrue();
        try (MinaSshdFx fx = MinaSshdFx.big(MIB, true, null)) {
            String url = fx.url("writer", "repo");
            cloneAndPush(fx.dir, fx.repo, url, url, fx.sshConfig(fx.wrapper));
            assertThat(fx.adapter.failures).isEmpty();
        }
    }

    /** Pushes a client repository holding a 384 MiB random file (incompressible) to an empty server: the upload body is streamed to a temporary file instead of being collected on the heap. */
    private static void pushWholeFile(Path dir, Path serverRepo, String pushUrl, List<String> extra) throws Exception {
        Path src = dir.resolve("src");
        ContainerFx.bigRepo(src, dir, MIB, false);
        List<String> p = new ArrayList<>(List.of("-R", src.toString(), "push", pushUrl));
        p.addAll(extra);
        ok(ContainerFx.hg(S06Scenes.HG, dir, src, p.toArray(String[]::new)), "push");
        S06Scenes.Run log = S06Scenes.hg(S06Scenes.HG, dir, dir, List.of("-R", serverRepo.toString(), "log", "-T", "{rev}:{phase} "), 120);
        assertThat(log.out().trim()).isEqualTo("0:public");
        ok(S06Scenes.hg(S06Scenes.HG, dir, dir, List.of("-R", serverRepo.toString(), "verify", "-q"), 900), "서버 저장소 verify");
    }

    private void httpPush(ContainerFx.Maker maker) throws Exception {
        assumeThat(Files.isExecutable(Path.of(S06Scenes.HG))).isTrue();
        try (ContainerFx fx = ContainerFx.empty(maker)) {
            pushWholeFile(fx.dir, fx.repo, fx.url("alice"), List.of());
            assertThat(fx.app.failures).isEmpty();
        }
    }

    @Test
    void pushOfA384MiBIncompressibleFileThroughTomcatWithBoundedHeap() throws Exception {
        httpPush((app, base, limit) -> ContainerHost.tomcat(app, base, limit));
    }

    @Test
    void pushOfA384MiBIncompressibleFileThroughJettyWithBoundedHeap() throws Exception {
        httpPush((app, base, limit) -> ContainerHost.jetty(app, limit));
    }

    @Test
    void pushOfA384MiBIncompressibleFileThroughMinaSshdWithBoundedHeap() throws Exception {
        assumeThat(Files.isExecutable(Path.of(S06Scenes.HG))).isTrue();
        try (MinaSshdFx fx = MinaSshdFx.empty()) {
            pushWholeFile(fx.dir, fx.repo, fx.url("writer", "repo"), fx.sshConfig(fx.wrapper));
            assertThat(fx.adapter.failures).isEmpty();
        }
    }
}
