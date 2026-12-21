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
 * 큰 응답이 메모리에 모이지 않고 흐르는지(S06 T-67, 9절; JVM {@code -Xmx256m}): 384 MiB 파일 하나가 든 저장소를 실제 Tomcat, Jetty,
 * MINA SSHD 위의 서버에서 실제 hg 가 clone 하고(서버는 이 시험 JVM 안에 있다), 큰 개정(파일 끝에 줄을 더한 개정)을 push 해 서버가 받아
 * 적용한 뒤 실제 hg verify 로 저장소를 확인한다.
 */
@Tag("heavy")
class ContainerHeavyTest {
    private static final int MIB = 384;

    private static void ok(S06Scenes.Run r, String what) {
        assertThat(r.code()).as(what + "\n" + r.out() + r.err()).isZero();
    }

    /** clone(-U), 갱신, 파일 끝에 줄 추가, 커밋을 하고 push 인자를 받아 push 한 뒤 서버 저장소의 verify 와 내용 크기를 확인한다. */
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

    /** 384 MiB 무작위 파일(압축 안 됨)이 든 클라이언트 저장소에서 빈 서버로 push 한다: 업로드 몸통이 힙에 모이지 않고 임시 파일로 흐른다. */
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
