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
package io.github.search5.hg4j.internal.push;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.internal.http.MiniContainer;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** The S03 10.3 call timings that have no golden scene (J-9, J-10, J-13): post-hook Java hooks are called only for applied changes, and on the thread that handles the request. */
class JavaHookTimingTest {
    @Test
    void postHooksAreNotCalledForACancelledRequestButShellPushkeyHooksStillRun() throws Exception {
        assumeTrue(Files.isExecutable(Path.of(S07Replay.HG)), "hg 가 없다");
        List<String> calls = Collections.synchronizedList(new ArrayList<>());
        HgHooks hooks = HgHooks.builder().onPostPushkey(c -> calls.add("postPushkey:" + c.key()))
                .onPostChangegroup(c -> calls.add("postChangegroup")).build();
        String cfg = "[hooks]\npushkey.rec = echo ran >> .hg/pushkey-ran\npretxnclose.no = exit 1\n";
        try (SceneFixture fx = SceneFixture.of("rc-bookmark-advance", cfg)) {
            PushResponse r = fx.receiver().unbundle(fx.request(0).hooks(hooks));
            assertThat(r.rejected()).isTrue();
            assertThat(Files.readString(fx.repo.resolve(".hg/pushkey-ran"))).as("셸 사후 훅은 hg 처럼 돈다(H-16)").isEqualTo("ran\n");
            assertThat(calls).as("취소된 push 에는 사후 Java 훅이 없다(J-9)").isEmpty();
        }
    }

    @Test
    void postHooksRunOnceForTheAppliedRequestOnTheRequestThread() throws Exception {
        assumeTrue(Files.isExecutable(Path.of(S07Replay.HG)), "hg 가 없다");
        List<String> calls = Collections.synchronizedList(new ArrayList<>());
        List<Thread> threads = Collections.synchronizedList(new ArrayList<>());
        HgHooks hooks = HgHooks.builder().onPostPushkey(c -> {
            calls.add("postPushkey:" + c.key());
            threads.add(Thread.currentThread());
        }).onPostChangegroup(c -> {
            calls.add("postChangegroup:" + c.nodes().size());
            threads.add(Thread.currentThread());
        }).build();
        try (SceneFixture fx = SceneFixture.of("rc-bookmark-advance", "")) {
            PushResponse r = fx.receiver().unbundle(fx.request(0).hooks(hooks));
            assertThat(r.rejected()).isFalse();
            assertThat(calls).containsExactly("postPushkey:main", "postChangegroup:1");
            assertThat(threads).as("요청을 처리하는 스레드에서 부른다(J-13)").containsOnly(Thread.currentThread());
        }
    }

    @Test
    void postChangegroupIsNotCalledWhenNothingNewAndNothingRevealed() throws Exception {
        assumeTrue(Files.isExecutable(Path.of(S07Replay.HG)), "hg 가 없다");
        List<String> calls = Collections.synchronizedList(new ArrayList<>());
        HgHooks hooks = HgHooks.builder().onPostChangegroup(c -> calls.add("postChangegroup")).build();
        try (SceneFixture fx = SceneFixture.of("rc-phase-only", "")) {
            PushResponse r = fx.receiver().unbundle(fx.request(0).hooks(hooks));
            assertThat(r.rejected()).isFalse();
            assertThat(calls).as("phase 만 바꾸는 요청에는 부르지 않는다(J-10)").isEmpty();
        }
        try (SceneFixture fx = SceneFixture.of("rc-bookmark-only", "")) {
            PushResponse r = fx.receiver().unbundle(fx.request(0).hooks(hooks));
            assertThat(r.rejected()).isFalse();
            assertThat(calls).as("bookmark 만 바꾸는 요청에도 부르지 않는다(J-10)").isEmpty();
        }
    }

    /**
     * J-14: even if the client disconnects while the {@code pretxnclose} hook is running, the follow-up for the closed change still happens: both the post shell hook and the post Java hook are called
     * and the change is applied.
     */
    @Test
    void postHooksStillRunWhenTheClientHangsUpWhileTheTransactionIsClosing() throws Exception {
        assumeTrue(Files.isExecutable(Path.of(S07Replay.HG)), "hg 가 없다");
        CountDownLatch posted = new CountDownLatch(1);
        List<String> calls = Collections.synchronizedList(new ArrayList<>());
        HgHooks hooks = HgHooks.builder().onPostChangegroup(c -> {
            calls.add("postChangegroup:" + c.nodes().size());
            posted.countDown();
        }).build();
        String cfg = "[web]\npush_ssl = false\nallow-push = *\n[hooks]\npretxnclose.slow = touch .hg/closing; sleep 2\n"
                + "changegroup.rec = echo ran >> .hg/changegroup-ran\n";
        try (SceneFixture fx = SceneFixture.of("rc-ff", cfg); Hg hg = Hg.open(fx.repo);
                MiniContainer c = new MiniContainer((req, res) -> HgHttpServer.builder(hg, HgServerPolicy.builder().hooks(hooks).build())
                        .enforceWebPermissions(true).allowAnonymousPush(true).build().service(req, res))) {
            byte[] body = fx.body(0);
            String heads = fx.heads(0) == null ? "666f726365" : fx.heads(0);
            Path log = fx.repo.resolve(".hg/changegroup-ran");
            try (Socket s = new Socket(InetAddress.getLoopbackAddress(), c.port())) {
                OutputStream out = s.getOutputStream();
                out.write(("POST /?cmd=unbundle&heads=" + heads + " HTTP/1.1\r\nHost: x\r\nContent-Type: application/mercurial-0.1\r\n"
                        + "Content-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                out.write(body);
                out.flush();
                // confirms the server is closing the transaction (the pretxnclose hook is running), then disconnects without reading the response
                Path closing = fx.repo.resolve(".hg/closing");
                for (int i = 0; i < 300 && !Files.exists(closing); i++) {
                    Thread.sleep(100);
                }
                assertThat(closing).as("pretxnclose 훅이 돌기 시작했다").exists();
                s.setSoLinger(true, 0);
            }
            assertThat(posted.await(30, TimeUnit.SECONDS)).as("사후 Java 훅이 불렸다").isTrue();
            assertThat(calls).hasSize(1);
            for (int i = 0; i < 100 && !Files.exists(log); i++) {
                Thread.sleep(100);
            }
            assertThat(Files.readString(log)).as("사후 셸 훅도 돌았다").isEqualTo("ran\n");
        }
    }
}
