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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** S06 gap-filling rules: T-21a, T-24b, 5.4 5a, T-6, T-8, T-2a and a 500 when a resolver throws. */
class S06GapRulesTest {
    private static final String NODE = "bad81ee0f28c44af83e0a2de782d0e667afbcfd7";

    private static Fakes.Res call(HgHttpServer s, Fakes.Req req) throws IOException {
        Fakes.Res res = new Fakes.Res();
        s.service(req.proxy(), res.proxy());
        return res;
    }

    private static Fakes.Req withProto(Fakes.Req r, long totalBytes, int pieceBytes) {
        long left = totalBytes;
        for (int i = 1; left > 0; i++) {
            int n = (int) Math.min(pieceBytes, left);
            r.header("X-HgProto-" + i, "a".repeat(n));
            left -= n;
        }
        return r;
    }

    // ---- S06 T-21a: when the {@code X-HgProto-<N>} headers add up to more than 1 MiB, the capability set is treated as empty and the answer is the normal one (no refusal)
    @Test
    void t21aProtoHeadersAbove1MiBAreTreatedAsEmptyAndTheAnswerIsNormal() throws Exception {
        long mib = 1L << 20;
        assertThat(HttpArgs.protoHeaders(withProto(new Fakes.Req("GET", "/", "cmd=heads"), mib, 65536).proxy()))
                .as("정확히 1 MiB 는 그대로").hasSize((int) mib);
        assertThat(HttpArgs.protoHeaders(withProto(new Fakes.Req("GET", "/", "cmd=heads"), mib + 1, 65536).proxy()))
                .as("1 MiB 를 한 바이트 넘으면 빈 것").isEmpty();
        try (ServerFixture fx = ServerFixture.linear()) {
            HgHttpServer s = HgHttpServer.builder(fx.hg, HgServerPolicy.defaults()).enforceWebPermissions(false).build();
            Fakes.Res r = call(s, withProto(new Fakes.Req("GET", "/", "cmd=heads"), mib + 4096, 65536));
            assertThat(r.status).as("거절하지 않는다").isEqualTo(200);
            assertThat(r.text()).startsWith(NODE.substring(0, 8));
        }
    }

    // ---- S06 T-24b, 4.1 busy, 5.4 5a: the bytes of the 503 body; the read permit is taken after steps 1 to 5, and write requests take no read permit (they have their own write permit)
    @Test
    void t24bBusyBodyBytesAndTheGatePositionAfterSteps1To5() throws Exception {
        HgEnvironment env = HgEnvironment.builder().limits(HgLimits.builder().maxConcurrentRequests(1)
                .maxConcurrentAnonymousRequests(1).requestGateWait(Duration.ofMillis(200)).build()).build();
        try (ServerFixture fx = ServerFixture.of("W1-linear", ServerFixture.BASE_RC, env)) {
            HgHttpServer s = HgHttpServer.builder(fx.hg, HgServerPolicy.defaults()).enforceWebPermissions(false)
                    .allowAnonymousPush(true).build();
            CountDownLatch inside = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            Fakes.Res blocked = new Fakes.Res();
            blocked.sink = new java.io.OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    inside.countDown();
                    try {
                        release.await(20, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        throw new IOException(e);
                    }
                }
            };
            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
                Future<?> holder = pool.submit(() -> {
                    s.service(new Fakes.Req("GET", "/", "cmd=heads").proxy(), blocked.proxy());
                    return null;
                });
                assertThat(inside.await(20, TimeUnit.SECONDS)).isTrue();
                Fakes.Res busy = call(s, new Fakes.Req("GET", "/", "cmd=heads"));
                assertThat(busy.status).isEqualTo(503);
                assertThat(busy.headers.get("retry-after")).isEqualTo("1");
                assertThat(busy.body.toByteArray()).isEqualTo("0\nserver busy\n".getBytes(StandardCharsets.ISO_8859_1));
                // refusals of steps 1 to 5 come before the permit, so they report their own status even when the gate is full
                assertThat(call(s, new Fakes.Req("DELETE", "/", "cmd=heads")).status).as("메서드 405").isEqualTo(405);
                assertThat(call(s, new Fakes.Req("GET", "/", "cmd=bogus")).status).as("모르는 명령 400").isEqualTo(400);
                assertThat(call(s, new Fakes.Req("GET", "/x", "cmd=heads")).status).as("주소 404").isEqualTo(404);
                // write requests take no read permit (they have their own write permit)
                Fakes.Res write = call(s, new Fakes.Req("POST", "/", "cmd=pushkey&namespace=bookmarks&key=gate&old=&new=" + NODE));
                assertThat(write.status).as("쓰기는 503 이 아니다").isNotEqualTo(503);
                release.countDown();
                holder.get(30, TimeUnit.SECONDS);
                assertThat(call(s, new Fakes.Req("GET", "/", "cmd=heads")).status).as("놓으면 회복").isEqualTo(200);
            } finally {
                release.countDown();
                pool.shutdownNow();
            }
        }
    }

    // ---- S06 T-6, T-8: Authorization is not interpreted, WWW-Authenticate is not emitted, and no session or cookie is used
    @Test
    void t6t8NoAuthorizationParsingNoChallengeHeaderNoSessionOrCookie() throws Exception {
        try (ServerFixture fx = ServerFixture.linear()) {
            // the fake request in Fakes.Req rejects calls such as getSession, getCookies and getHeaders with AssertionError
            HgHttpServer s = HgHttpServer.builder(fx.hg, HgServerPolicy.defaults()).build();
            Fakes.Res denied = call(s, new Fakes.Req("POST", "/", "cmd=pushkey&namespace=bookmarks&key=a&old=&new=" + NODE));
            assertThat(denied.status).isEqualTo(401);
            assertThat(denied.headers).doesNotContainKey("www-authenticate");
            Fakes.Res withHeader = call(s, new Fakes.Req("POST", "/", "cmd=pushkey&namespace=bookmarks&key=a&old=&new=" + NODE)
                    .header("Authorization", "Basic YWRtaW46MTIzNA=="));
            assertThat(withHeader.status).as("Authorization 은 인증이 아니다").isEqualTo(401);
            assertThat(withHeader.headers).doesNotContainKey("www-authenticate");
            assertThat(withHeader.headers).doesNotContainKey("set-cookie");
            assertThat(Files.exists(fx.repo.resolve(".hg/bookmarks")) ? Files.readString(fx.repo.resolve(".hg/bookmarks")) : "")
                    .doesNotContain("a ");
        }
    }

    // ---- S06: when a resolver throws, the request fails (500) and nothing is written
    @Test
    void aThrowingUserOrReadOnlyResolverFailsTheRequestWith500AndWritesNothing() throws Exception {
        try (ServerFixture fx = ServerFixture.linear()) {
            HgHttpServer userBoom = HgHttpServer.builder(fx.hg, HgServerPolicy.defaults()).enforceWebPermissions(false)
                    .remoteUser(r -> {
                        throw new IllegalStateException("user resolver failed");
                    }).build();
            HgHttpServer roBoom = HgHttpServer.builder(fx.hg, HgServerPolicy.defaults()).enforceWebPermissions(false)
                    .allowAnonymousPush(true).readOnlyResolver(r -> {
                        throw new IllegalStateException("read-only resolver failed");
                    }).build();
            for (HgHttpServer s : new HgHttpServer[] {userBoom, roBoom}) {
                Fakes.Res r = call(s, new Fakes.Req("POST", "/", "cmd=pushkey&namespace=bookmarks&key=boom&old=&new=" + NODE));
                assertThat(r.status).isEqualTo(500);
                assertThat(r.text()).doesNotContain("Exception").doesNotContain("resolver failed");
            }
            assertThat(Files.exists(fx.repo.resolve(".hg/bookmarks")) ? Files.readString(fx.repo.resolve(".hg/bookmarks")) : "")
                    .doesNotContain("boom");
        }
    }

    // ---- S06 T-2a: when the excluded-bookmark predicate throws, the request fails and nothing is written
    @Test
    void t2aAThrowingBookmarkExclusionFailsTheRequestAndWritesNothing() throws Exception {
        HgEnvironment env = HgEnvironment.builder().bookmarkExclusion(name -> {
            throw new IllegalStateException("exclusion failed");
        }).build();
        try (ServerFixture fx = ServerFixture.of("W1-linear", ServerFixture.BASE_RC, env)) {
            HgHttpServer s = HgHttpServer.builder(fx.hg, HgServerPolicy.defaults()).enforceWebPermissions(false)
                    .allowAnonymousPush(true).build();
            Fakes.Res w = call(s, new Fakes.Req("POST", "/", "cmd=pushkey&namespace=bookmarks&key=excl&old=&new=" + NODE));
            assertThat(w.status == 200 && w.text().startsWith("1")).as("쓰기는 성공하지 않는다: " + w.status + " " + w.text()).isFalse();
            assertThat(w.text()).doesNotContain("exclusion failed").doesNotContain("Exception");
            assertThat(Files.exists(fx.repo.resolve(".hg/bookmarks")) ? Files.readString(fx.repo.resolve(".hg/bookmarks")) : "")
                    .doesNotContain("excl");
        }
    }
}
