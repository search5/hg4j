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
import io.github.search5.hg4j.internal.query.HeapInjection;
import io.github.search5.hg4j.internal.wire.WireResponse;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * 응답을 만들거나 흘려 쓰다 힙이 모자라도 {@code OutOfMemoryError} 가 서블릿, SSH 세션으로 나가지 않고,
 * 잘린 응답은 정상 끝으로 보이지 않으며, 이미 반영된 push 는 실패로 알리지 않는다. 주입 자리는 JVM 전체의 값이라 직렬이다.
 */
@Tag("serial")
class ResponseHeapRuleTest {
    @AfterEach
    void clear() {
        HeapInjection.at = null;
    }

    private static MiniContainer.Servlet guarded(HgHttpServer s, AtomicReference<Throwable> escaped) {
        return (req, res) -> {
            try {
                s.service(req, res);
            } catch (Error e) {
                escaped.set(e);
                throw e;
            }
        };
    }

    private static HgHttpServer http(ServerFixture fx) {
        return HgHttpServer.builder(fx.hg, HgServerPolicy.defaults()).build();
    }

    @Test
    void httpAnswersInsteadOfThrowing() throws Exception {
        try (ServerFixture fx = ServerFixture.linear()) {
            AtomicReference<Throwable> escaped = new AtomicReference<>();
            try (MiniContainer c = new MiniContainer(guarded(http(fx), escaped))) {
                HeapInjection.at = "wire.body"::equals;
                for (String cmd : List.of("heads", "capabilities", "getbundle", "stream_out")) {
                    // 글 응답도 흐름 응답도 아무것도 보내기 전의 힙 부족이라 503 + Retry-After: 1(S06 T-24d)
                    RawHttp.Response r = RawHttp.get(c.port(), "/?cmd=" + cmd);
                    assertThat(r.status()).as(cmd).isEqualTo(503);
                    assertThat(r.header("retry-after")).as(cmd).isEqualTo("1");
                    if (cmd.equals("heads") || cmd.equals("capabilities")) {
                        assertThat(r.text()).as(cmd + ": 본문 규약은 replyBusy 와 같다").isEqualTo("0\nserver busy\n");
                    }
                }
                assertThat(escaped.get()).isNull();
                HeapInjection.at = null;
                assertThat(RawHttp.get(c.port(), "/?cmd=heads").status()).as("거절 뒤에도 서버는 정상").isEqualTo(200);
            }
        }
    }

    /**
     * 글 응답의 본문을 쓰던 중(컨테이너가 일부를 이미 내보낸 뒤) 힙이 모자라면 상태를 바꿀 수 없으므로 503 이 아니라 연결을 끊어 정상 끝으로 보이지
     * 않게 한다(S06 T-24d). 컨테이너의 쓰기에서 첫 절반을 내보낸 뒤 {@code OutOfMemoryError} 를 던지는 응답으로 흉내 낸다.
     */
    @Test
    void aTextBodyThatRunsOutOfHeapAfterPartOfItWentOutIsCutNotCompleted() throws Exception {
        try (ServerFixture fx = ServerFixture.linear()) {
            AtomicReference<Throwable> escaped = new AtomicReference<>();
            HgHttpServer server = http(fx);
            try (MiniContainer c = new MiniContainer((req, res) -> {
                jakarta.servlet.ServletOutputStream real = res.getOutputStream();
                jakarta.servlet.ServletOutputStream half = new jakarta.servlet.ServletOutputStream() {
                    @Override
                    public void write(int b) throws IOException {
                        real.write(b);
                    }

                    @Override
                    public void write(byte[] b, int off, int len) throws IOException {
                        real.write(b, off, len / 2);
                        real.flush(); // 앞 절반은 이미 나갔다
                        throw new OutOfMemoryError("container ran out of memory while writing");
                    }

                    @Override
                    public void flush() throws IOException {
                        real.flush();
                    }

                    @Override
                    public boolean isReady() {
                        return true;
                    }

                    @Override
                    public void setWriteListener(jakarta.servlet.WriteListener l) {
                        throw new UnsupportedOperationException();
                    }
                };
                jakarta.servlet.http.HttpServletResponse wrapped = (jakarta.servlet.http.HttpServletResponse) java.lang.reflect.Proxy
                        .newProxyInstance(getClass().getClassLoader(), new Class<?>[] {jakarta.servlet.http.HttpServletResponse.class},
                                (p, m, a) -> {
                                    try {
                                        return m.getName().equals("getOutputStream") ? half : m.invoke(res, a);
                                    } catch (java.lang.reflect.InvocationTargetException e) {
                                        throw e.getCause();
                                    }
                                });
                try {
                    server.service(req, wrapped);
                } catch (Error e) {
                    escaped.set(e);
                    throw e;
                }
            })) {
                for (String cmd : List.of("heads", "capabilities")) {
                    RawHttp.Response r = RawHttp.get(c.port(), "/?cmd=" + cmd);
                    assertThat(r.status()).as(cmd + ": 이미 보낸 상태").isEqualTo(200);
                    assertThat(r.truncated()).as(cmd + ": 끊어서 정상 끝으로 보이지 않는다").isTrue();
                }
                assertThat(escaped.get()).as("오류가 서블릿으로 나가지 않는다").isNull();
            }
        }
    }

    /**
     * S06 T-24d: 명령을 처리하다 힙이 모자라 거절할 때는 허가 대기 초과(T-24b)와 같이 503, {@code Retry-After: 1}, 본문
     * {@code 0\nserver busy\n}(내부 정보 없음)이고, 거절 뒤에도 서버는 다음 요청에 정상으로 답한다.
     */
    @Test
    void aHeapRefusalIs503WithoutInternalDetailAndTheServerKeepsAnswering() throws Exception {
        try (ServerFixture fx = ServerFixture.linear()) {
            AtomicReference<Throwable> escaped = new AtomicReference<>();
            try (MiniContainer c = new MiniContainer(guarded(http(fx), escaped))) {
                HeapInjection.at = "wire.dispatch"::equals;
                for (String cmd : List.of("heads", "capabilities", "getbundle", "branchmap", "listkeys&namespace=bookmarks")) {
                    RawHttp.Response r = RawHttp.get(c.port(), "/?cmd=" + cmd);
                    assertThat(r.status()).as(cmd).isEqualTo(503);
                    assertThat(r.header("retry-after")).as(cmd).isEqualTo("1");
                    assertThat(r.text()).as(cmd).isEqualTo("0\nserver busy\n");
                }
                HeapInjection.at = null;
                assertThat(RawHttp.get(c.port(), "/?cmd=heads").status()).as("거절 뒤에도 서버는 정상").isEqualTo(200);
                assertThat(escaped.get()).isNull();
            }
        }
    }

    /** 보내기 전에 흐름이 힙 부족으로 실패해도(상태 전) 503 이다. */
    @Test
    void aStreamThatRunsOutOfHeapBeforeAnyByteIs503() throws Exception {
        WireResponse oom = WireResponse.of(WireResponse.Kind.STREAM, out -> {
            throw new OutOfMemoryError("injected");
        });
        try (MiniContainer c = new MiniContainer((req, res) -> {
            if (StreamReply.write(res, oom, null, -1, 3, false, true, 8192) == StreamReply.Outcome.FAILED_BEFORE_COMMIT_HEAP) {
                res.setHeader("Retry-After", "1");
                res.setStatus(503);
            }
        })) {
            assertThat(RawHttp.get(c.port(), "/").status()).isEqualTo(503);
        }
    }

    /** SSH 는 허가 대기 초과와 같은 {@code abort: server busy} 로 알리고, 다음 요청이 같은 서버에서 정상이다. */
    @Test
    void sshHeapRefusalSaysServerBusyAndTheNextSessionWorks() throws Exception {
        try (ServerFixture fx = ServerFixture.linear()) {
            HgSshServer s = HgSshServer.builder(fx.hg, HgServerPolicy.defaults()).build();
            for (String in : List.of("heads\n", "getbundle\n* 0\n", "stream_out\n")) {
                HeapInjection.at = "wire.dispatch"::equals;
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                s.handle(new ByteArrayInputStream(in.getBytes(StandardCharsets.US_ASCII)), out, err, false);
                assertThat(err.toString(StandardCharsets.UTF_8)).as(in).isEqualTo("abort: server busy\n");
                assertThat(out.size()).as(in).isZero();
            }
            HeapInjection.at = null;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            s.handle(new ByteArrayInputStream("heads\n".getBytes(StandardCharsets.US_ASCII)), out, new ByteArrayOutputStream(), false);
            assertThat(out.toString(StandardCharsets.ISO_8859_1)).isNotEmpty();
        }
    }

    @Test
    void streamFailureAfterTheStatusIsCut() throws Exception {
        WireResponse oom = WireResponse.of(WireResponse.Kind.STREAM, out -> {
            byte[] chunk = new byte[100_000];
            new java.util.Random(1).nextBytes(chunk);
            out.write(chunk);
            throw new OutOfMemoryError("injected");
        });
        AtomicReference<Throwable> escaped = new AtomicReference<>();
        try (MiniContainer c = new MiniContainer((req, res) -> {
            try {
                StreamReply.write(res, oom, null, -1, 3, false, true, 8192);
            } catch (Error e) {
                escaped.set(e);
                throw e;
            }
        })) {
            RawHttp.Response r = RawHttp.get(c.port(), "/");
            assertThat(r.truncated()).isTrue();
            assertThat(escaped.get()).isNull();
        }
    }

    @Test
    void sshSessionEndsWithAbortInsteadOfThrowing() throws Exception {
        try (ServerFixture fx = ServerFixture.linear()) {
            HgSshServer s = HgSshServer.builder(fx.hg, HgServerPolicy.defaults()).build();
            for (String in : List.of("heads\n", "getbundle\n* 0\n", "stream_out\n")) {
                HeapInjection.at = "wire.body"::equals;
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                s.handle(new ByteArrayInputStream(in.getBytes(StandardCharsets.US_ASCII)), out, err, false);
                assertThat(err.toString(StandardCharsets.UTF_8)).as(in).contains("abort: request failed");
            }
        }
    }

    @Test
    void anAppliedPushIsNotReportedAsFailed() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        try (ServerFixture fx = ServerFixture.linear();
                MiniContainer c = new MiniContainer(HgHttpServer.builder(fx.hg, HgServerPolicy.defaults()).allowAnonymousPush(true).build()::service)) {
            Path client = fx.work.resolve("client");
            assertThat(TestHg.run(fx.work, "clone", "-q", fx.repo.toString(), client.toString()).rc()).isZero();
            List<String> failed = new ArrayList<>();
            int n = 0;
            for (String at : List.of("exchange.committed", "txn.postclose", "push.reply")) {
                Files.writeString(client.resolve("n" + n), at);
                assertThat(TestHg.run(client, "ci", "-qAm", at, "-d", "9 0").rc()).isZero();
                n++;
                HeapInjection.at = at::equals;
                var push = TestHg.run(client, "push", "http://127.0.0.1:" + c.port() + "/");
                HeapInjection.at = null;
                if (push.rc() != 0) {
                    failed.add(at + ": " + push.out());
                }
                String tip = TestHg.run(client, "log", "-r", "tip", "-T", "{node}").out();
                assertThat(TestHg.run(fx.repo, "log", "-r", tip, "-T", "{node}").out()).as(at + " 반영").isEqualTo(tip);
            }
            assertThat(failed).isEmpty();
        }
    }

    /** SSH push 도 반영 뒤의 힙 부족을 실패로 알리지 않는다(S06 T-29c, 12202). */
    @Test
    void anAppliedSshPushIsNotReportedAsFailed() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        try (ServerFixture fx = ServerFixture.linear()) {
            Path client = fx.work.resolve("client");
            assertThat(TestHg.run(fx.work, "clone", "-q", fx.repo.toString(), client.toString()).rc()).isZero();
            HgSshServer s = HgSshServer.builder(fx.hg, HgServerPolicy.defaults()).build();
            int n = 0;
            for (String at : List.of("exchange.committed", "txn.postclose", "push.reply")) {
                Files.writeString(client.resolve("s" + n), at);
                assertThat(TestHg.run(client, "ci", "-qAm", at, "-d", "9 0").rc()).isZero();
                Path file = fx.work.resolve("push" + n++ + ".hg");
                assertThat(TestHg.run(client, "bundle", "-q", "-t", "none-v2", "--base", ".^", "-r", ".", file.toString()).rc()).isZero();
                // push 는 replycaps 파트가 있어야 한다: 파일 bundle 의 머리(HG20, 빈 파라미터) 뒤에 끼운다
                byte[] plain = Files.readAllBytes(file);
                java.io.ByteArrayOutputStream withCaps = new java.io.ByteArrayOutputStream();
                var w = io.github.search5.hg4j.internal.exchange.Bundle2Writer.create(withCaps,
                        io.github.search5.hg4j.internal.exchange.Bundle2Writer.Compression.NONE);
                w.writePart("replycaps", List.of(), "HG20\nerror=abort".getBytes(StandardCharsets.US_ASCII));
                withCaps.write(plain, 8, plain.length - 8);
                byte[] bundle = withCaps.toByteArray();
                java.io.ByteArrayOutputStream in = new java.io.ByteArrayOutputStream();
                in.writeBytes("unbundle\nheads 10\n666f726365".getBytes(StandardCharsets.US_ASCII));
                in.writeBytes((bundle.length + "\n").getBytes(StandardCharsets.US_ASCII));
                in.writeBytes(bundle);
                in.writeBytes("0\n".getBytes(StandardCharsets.US_ASCII));
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                HeapInjection.at = at::equals;
                s.handle(new ByteArrayInputStream(in.toByteArray()), out, err, false);
                HeapInjection.at = null;
                assertThat(err.toString(StandardCharsets.UTF_8) + out.toString(StandardCharsets.ISO_8859_1)).as(at).doesNotContain("abort");
                assertThat(out.toString(StandardCharsets.ISO_8859_1)).as(at).contains("HG20");
                String tip = TestHg.run(client, "log", "-r", "tip", "-T", "{node}").out();
                assertThat(TestHg.run(fx.repo, "log", "-r", tip, "-T", "{node}").out()).as(at + " 반영").isEqualTo(tip);
            }
        }
    }

    @Test
    void lfsRequestsAnswerInsteadOfThrowing() throws Exception {
        try (S09Fx fx = S09Fx.start("lfs", S09Support.LFS_RC)) {
            String oid = S09Support.oid("hello lfs text file\n".getBytes(StandardCharsets.UTF_8));
            String type = "application/vnd.git-lfs+json";
            List<String[]> headers = List.of(new String[] {"Accept", type}, new String[] {"Content-Type", type});
            String item = "{\"oid\":\"" + oid + "\",\"size\":20}";
            HeapInjection.at = "lfs.get"::equals;
            // 힙 부족 거절은 503 + Retry-After: 1(S09 L-34e)
            RawHttp.Response got = RawHttp.send(fx.port(), "GET", "/.hg/lfs/objects/" + oid, List.<String[]>of(), new byte[0]);
            assertThat(got.status()).isEqualTo(503);
            assertThat(got.header("retry-after")).isEqualTo("1");
            HeapInjection.at = "lfs.batch"::equals;
            RawHttp.Response small = RawHttp.send(fx.port(), "POST", "/.git/info/lfs/objects/batch", headers,
                    ("{\"operation\":\"download\",\"objects\":[" + item + "]}").getBytes(StandardCharsets.UTF_8));
            assertThat(small.status()).isEqualTo(503);
            assertThat(small.header("retry-after")).isEqualTo("1");
            assertThat(small.body()).isEmpty();
            int[] seen = {0};
            HeapInjection.at = name -> name.equals("lfs.batch") && ++seen[0] == 900;
            RawHttp.Response big = RawHttp.send(fx.port(), "POST", "/.git/info/lfs/objects/batch", headers,
                    ("{\"operation\":\"download\",\"objects\":[" + (item + ",").repeat(999) + item + "]}").getBytes(StandardCharsets.UTF_8));
            assertThat(big.truncated()).as("잘린 응답은 정상 끝으로 보이지 않는다").isTrue();
        }
    }

    @Test
    void aRealSshClientSeesAnAppliedPushAsSuccessful() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        try (ServerFixture fx = ServerFixture.linear();
                io.github.search5.hg4j.internal.ssh.SshBridge bridge = new io.github.search5.hg4j.internal.ssh.SshBridge(fx.hg,
                        java.util.Map.of(), fx.work, true, HgServerPolicy.defaults())) {
            Path client = fx.work.resolve("client");
            assertThat(TestHg.run(fx.work, "clone", "-q", fx.repo.toString(), client.toString()).rc()).isZero();
            int n = 0;
            for (String at : List.of("exchange.committed", "txn.postclose", "push.reply")) {
                Files.writeString(client.resolve("n" + n++), at);
                assertThat(TestHg.run(client, "ci", "-qAm", at, "-d", "9 0").rc()).isZero();
                HeapInjection.at = at::equals;
                var push = TestHg.run(client, "push", "--config", "ui.ssh=" + bridge.uiSsh(), "ssh://u@h/r");
                HeapInjection.at = null;
                assertThat(push.rc()).as(at + ": " + push.out() + bridge.failures).isZero();
                String tip = TestHg.run(client, "log", "-r", "tip", "-T", "{node}").out();
                assertThat(TestHg.run(fx.repo, "log", "-r", tip, "-T", "{node}").out()).as(at + " 반영").isEqualTo(tip);
            }
        }
    }
}
