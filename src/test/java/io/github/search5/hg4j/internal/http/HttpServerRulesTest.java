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
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import jakarta.servlet.http.HttpServletRequest;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Implementation tests for S06 rules that the reference vectors do not cover: T-1, T-2, T-4, T-5, T-7, T-8, T-10, T-20, T-24c (write permits), T-29a, T-30, T-31, T-32, T-37, T-67, T-68, concurrent-request permits and the hook {@code HG_URL}. */
// serial only: some tests measure the 300 ms request-gate wait
@Tag("serial")
class HttpServerRulesTest {
    private static final String HEADS = "bad81ee0f28c44af83e0a2de782d0e667afbcfd7 b6ff8ee0391d469b7f2d52e5314f6f413b0c6ab8\n";
    private static final String NODE = "bad81ee0f28c44af83e0a2de782d0e667afbcfd7";

    private static HgHttpServer.Builder anyone(ServerFixture fx, HgServerPolicy policy) {
        return HgHttpServer.builder(fx.hg, policy).enforceWebPermissions(false).allowAnonymousPush(true);
    }

    private static Fakes.Res call(HgHttpServer s, Fakes.Req req) throws IOException {
        Fakes.Res res = new Fakes.Res();
        s.service(req.proxy(), res.proxy());
        return res;
    }

    // ---- T-1, T-5, T-8 ----

    @Test
    void serviceWorksDirectlyWithoutInitAndWithoutParameterApi() throws Exception {
        try (ServerFixture fx = ServerFixture.linear()) {
            HgHttpServer s = anyone(fx, HgServerPolicy.defaults()).build();
            Fakes.Res r = call(s, new Fakes.Req("GET", "/", "cmd=heads&junk=%zz&%&=&&x"));
            assertThat(r.status).isEqualTo(200);
            assertThat(r.text()).isEqualTo(HEADS.stripTrailing().concat("\n"));
            assertThat(r.headers.get("content-type")).isEqualTo("application/mercurial-0.1");
        }
    }

    // ---- T-7 ----

    @Test
    void errorBodiesCarryNoPathExceptionNameOrTrace() throws Exception {
        try (ServerFixture fx = ServerFixture.linear()) {
            HgHttpServer s = anyone(fx, HgServerPolicy.defaults()).build();
            List<Fakes.Req> bad = List.of(new Fakes.Req("GET", "/x", "cmd=heads"), new Fakes.Req("GET", "/", "cmd=bogus"),
                    new Fakes.Req("GET", "/", "cmd=lookup"), new Fakes.Req("GET", "/", "cmd=heads&cmd=heads"),
                    new Fakes.Req("DELETE", "/", "cmd=heads"), new Fakes.Req("GET", "/", "cmd=unbundle&heads=zz"),
                    new Fakes.Req("POST", "/", "cmd=unbundle&heads=666f726365").body("HG10UN\0\0\0\0\0\0\0\0\0\0\0\0JUNKJUNK".getBytes(StandardCharsets.ISO_8859_1)),
                    new Fakes.Req("POST", "/", "cmd=debugwireargs").header("X-HgArgs-Post", "5").body("one=a".getBytes(StandardCharsets.ISO_8859_1)),
                    new Fakes.Req("GET", "/%zz", "cmd=heads"), new Fakes.Req("GET", "/", "cmd=getbundle&common=zz"));
            for (Fakes.Req q : bad) {
                Fakes.Res r = call(s, q);
                String body = r.text();
                assertThat(body).as(q.method + " " + q.uri + "?" + q.query).doesNotContain(fx.work.toString()).doesNotContain("Exception")
                        .doesNotContain("\tat ").doesNotContain("io.github");
            }
        }
    }

    // ---- T-20 ----

    @Test
    void argumentLimitsAreCheckedBeforeReadingAndNeverPreallocate() throws Exception {
        HgEnvironment env = HgEnvironment.builder().limits(HgLimits.builder().requestArgumentMaxBytes(1024).build()).build();
        try (ServerFixture fx = ServerFixture.of("W1-linear", ServerFixture.BASE_RC, env)) {
            HgHttpServer s = anyone(fx, HgServerPolicy.defaults()).build();
            Fakes.Req big = new Fakes.Req("POST", "/", "cmd=debugwireargs").header("X-HgArgs-Post", "2000")
                    .body(new byte[2000]);
            assertThat(call(s, big).status).isEqualTo(413);
            assertThat(big.bodyBytesRead).as("한도를 넘는 선언은 본문을 읽지 않는다").isZero();
            Fakes.Req header = new Fakes.Req("GET", "/", "cmd=lookup").header("X-HgArg-1", "key=" + "a".repeat(2000));
            assertThat(call(s, header).status).isEqualTo(413);
            for (String huge : List.of("99999999999999999999999999", "18446744073709551616", "9223372036854775808")) {
                Fakes.Req r = new Fakes.Req("POST", "/", "cmd=known").header("X-HgArgs-Post", huge).body(new byte[10]);
                assertThat(call(s, r).status).as(huge).isEqualTo(413);
            }
            for (String bad : List.of("-1", "+5", "5 ", "0x10", "", "1e3", "٣")) {
                Fakes.Req r = new Fakes.Req("POST", "/", "cmd=known").header("X-HgArgs-Post", bad).body(new byte[10]);
                assertThat(call(s, r).status).as("'" + bad + "'").isEqualTo(400);
            }
            Fakes.Req exact = new Fakes.Req("POST", "/", "cmd=lookup").header("X-HgArgs-Post", "7").body("key=tip".getBytes(StandardCharsets.ISO_8859_1));
            assertThat(call(s, exact).status).isEqualTo(200);
        }
    }

    // ---- T-31, T-32 ----

    @Test
    void batchArgumentsReadForClassificationAreKeptForAnotherServerObject() throws Exception {
        try (ServerFixture fx = ServerFixture.linear()) {
            AtomicInteger pushkeys = new AtomicInteger();
            HgServerPolicy policy = HgServerPolicy.builder().hooks(HgHooks.builder().onPostPushkey(c -> pushkeys.incrementAndGet()).build()).build();
            HgHttpServer first = anyone(fx, policy).allowBatchedWrites(true).build();
            HgHttpServer second = anyone(fx, policy).allowBatchedWrites(true).build();
            byte[] args = ("cmds=heads+%3Bpushkey+namespace%3Dbookmarks%2Ckey%3Dk2%2Cold%3D%2Cnew%3D" + NODE).getBytes(StandardCharsets.ISO_8859_1);
            Fakes.Req req = new Fakes.Req("POST", "/", "cmd=batch").header("X-HgArgs-Post", String.valueOf(args.length)).body(args);
            assertThat(first.isWriteRequest(req.proxy())).isTrue();
            long afterClassify = req.bodyBytesRead;
            assertThat(afterClassify).isEqualTo(args.length);
            assertThat(first.isWriteRequest(req.proxy())).as("여러 번 불러도 같다").isTrue();
            assertThat(req.bodyBytesRead).isEqualTo(afterClassify);
            Fakes.Res r = call(second, req);
            assertThat(r.status).isEqualTo(200);
            assertThat(r.text()).startsWith(HEADS.substring(0, HEADS.length() - 1)).contains(";1\n");
            assertThat(req.bodyBytesRead).as("보관분이 있으면 본문을 다시 읽지 않는다").isEqualTo(afterClassify);
            assertThat(pushkeys.get()).isEqualTo(1);
        }
    }

    @Test
    void classificationDoesNotReadUnbundleBodiesAndTreatsBrokenBatchAsWrite() throws Exception {
        try (ServerFixture fx = ServerFixture.linear()) {
            HgHttpServer s = anyone(fx, HgServerPolicy.defaults()).build();
            Fakes.Req unbundle = new Fakes.Req("POST", "/", "cmd=unbundle&heads=666f726365").body(new byte[100]);
            assertThat(s.isWriteRequest(unbundle.proxy())).isTrue();
            assertThat(unbundle.bodyBytesRead).isZero();
            for (String q : List.of("cmd=batch", "cmd=batch&cmds=", "cmd=batch&cmds=heads", "cmd=batch&cmds=heads+%3B")) {
                assertThat(s.isWriteRequest(new Fakes.Req("GET", "/", q).proxy())).as("해석할 수 없는 batch 는 쓰기: " + q).isTrue();
            }
            assertThat(s.isWriteRequest(new Fakes.Req("GET", "/", "cmd=batch&cmds=bogus+").proxy())).as("해석은 되고 쓰기가 없다").isFalse();
            assertThat(s.isWriteRequest(new Fakes.Req("GET", "/", "cmd=batch&cmds=heads+").proxy())).isFalse();
            assertThat(s.isWriteRequest(new Fakes.Req("GET", "/", "cmd=bogus").proxy())).isFalse();
            assertThat(s.isWriteRequest(new Fakes.Req("GET", "/x", "cmd=pushkey").proxy())).isFalse();
            assertThat(s.isWriteRequest(new Fakes.Req("GET", "/", "").proxy())).isFalse();
            assertThat(s.isWriteRequest(new Fakes.Req("GET", "/", "cmd=heads&cmd=heads").proxy())).isTrue();
        }
    }

    // ---- T-30 ----

    @Test
    void userAndReadOnlyResolversRunAtMostOncePerRequest() throws Exception {
        try (ServerFixture fx = ServerFixture.linear()) {
            AtomicInteger users = new AtomicInteger();
            AtomicInteger ros = new AtomicInteger();
            HgHttpServer s = HgHttpServer.builder(fx.hg, HgServerPolicy.defaults()).enforceWebPermissions(true)
                    .remoteUser(r -> {
                        users.incrementAndGet();
                        return "u";
                    }).readOnlyResolver((HttpServletRequest r) -> {
                        ros.incrementAndGet();
                        return false;
                    }).build();
            Fakes.Res w = call(s, new Fakes.Req("POST", "/", "cmd=pushkey&namespace=bookmarks&key=a&old=&new=" + NODE));
            assertThat(w.status).isEqualTo(200);
            assertThat(users.get()).isEqualTo(1);
            assertThat(ros.get()).isEqualTo(1);
            Fakes.Res rd = call(s, new Fakes.Req("GET", "/", "cmd=heads"));
            assertThat(rd.status).isEqualTo(200);
            assertThat(ros.get()).as("읽기 요청에는 읽기 전용 판정을 부르지 않는다").isEqualTo(1);
        }
    }

    @Test
    void readOnlyRejectsWholeBatchWithoutRunningAnythingOrHooks() throws Exception {
        try (ServerFixture fx = ServerFixture.linear()) {
            AtomicInteger hooks = new AtomicInteger();
            HgServerPolicy policy = HgServerPolicy.builder().readOnly(true).hooks(HgHooks.builder().onPrePushkey(c -> {
                hooks.incrementAndGet();
                return true;
            }).onPreTransaction(c -> {
                hooks.incrementAndGet();
                return true;
            }).build()).build();
            HgHttpServer s = anyone(fx, policy).build();
            String cmds = "heads+%3Bpushkey+namespace%3Dbookmarks%2Ckey%3Dk2%2Cold%3D%2Cnew%3D" + NODE;
            Fakes.Res r = call(s, new Fakes.Req("POST", "/", "cmd=batch&cmds=" + cmds));
            assertThat(r.status).isEqualTo(403);
            assertThat(r.text()).isEqualTo("0\nrepository is read-only\n");
            assertThat(hooks.get()).isZero();
            Fakes.Res rd = call(s, new Fakes.Req("POST", "/", "cmd=batch&cmds=heads+"));
            assertThat(rd.status).isEqualTo(200);
        }
    }

    // ---- T-68: read requests and refused requests leave no temporary files ----

    private static java.util.Set<String> files(Path root) throws IOException {
        try (var w = java.nio.file.Files.walk(root)) {
            return w.filter(java.nio.file.Files::isRegularFile).map(f -> root.relativize(f).toString())
                    .collect(java.util.stream.Collectors.toCollection(java.util.TreeSet::new));
        }
    }

    @Test
    void readRequestsAndRejectedRequestsLeaveNoFilesBehind() throws Exception {
        try (ServerFixture fx = ServerFixture.linear()) {
            HgServerPolicy policy = HgServerPolicy.builder().readOnly(true).build();
            HgHttpServer s = anyone(fx, policy).build();
            java.util.Set<String> before = files(fx.repo);
            for (String q : new String[] {"cmd=heads", "cmd=listkeys&namespace=bookmarks", "cmd=capabilities", "cmd=nosuchcommand",
                "cmd=known&nodes=" + NODE, "cmd=getbundle&heads=" + NODE + "&common=" + "0".repeat(40)}) {
                call(s, new Fakes.Req("GET", "/", q));
            }
            Fakes.Res rejected = call(s, new Fakes.Req("POST", "/", "cmd=batch&cmds=heads+%3Bpushkey+namespace%3Dbookmarks%2Ckey%3Dk2%2Cold%3D%2Cnew%3D" + NODE));
            assertThat(rejected.status).isEqualTo(403);
            assertThat(files(fx.repo)).as("읽기와 거절한 요청 뒤의 파일 목록").isEqualTo(before);
        }
    }

    // ---- T-29a ----

    @Test
    void lostAnswerOfAConfirmedWriteStillEndsNormallyAndRunsPostHooks() throws Exception {
        try (ServerFixture fx = ServerFixture.linear()) {
            AtomicInteger posts = new AtomicInteger();
            HgServerPolicy policy = HgServerPolicy.builder().hooks(HgHooks.builder().onPostPushkey(c -> posts.incrementAndGet()).build()).build();
            HgHttpServer s = anyone(fx, policy).build();
            Fakes.Res res = new Fakes.Res();
            res.sink = Fakes.failingAfter(0);
            s.service(new Fakes.Req("POST", "/", "cmd=pushkey&namespace=bookmarks&key=lost&old=&new=" + NODE).proxy(), res.proxy());
            assertThat(posts.get()).isEqualTo(1);
            Fakes.Res rd = call(s, new Fakes.Req("GET", "/", "cmd=listkeys&namespace=bookmarks"));
            assertThat(rd.text()).contains("lost\t" + NODE);
            for (byte[] bundle : List.of("HG10UN\0\0\0\0\0\0\0\0\0\0\0\0".getBytes(StandardCharsets.ISO_8859_1),
                    "HG20\0\0\0\0\0\0\0\0".getBytes(StandardCharsets.ISO_8859_1))) {
                Fakes.Res lost = new Fakes.Res();
                lost.sink = Fakes.failingAfter(0);
                s.service(new Fakes.Req("POST", "/", "cmd=unbundle&heads=666f726365").body(bundle).proxy(), lost.proxy());
            }
            Fakes.Res lostRead = new Fakes.Res();
            lostRead.sink = Fakes.failingAfter(0);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> s.service(new Fakes.Req("GET", "/", "cmd=heads").proxy(), lostRead.proxy()))
                    .isInstanceOf(IOException.class);
        }
    }

    // ---- T-4, T-37 ----

    @Test
    void preTransactionRunsOncePerWriteWithOperationAndRejects() throws Exception {
        try (ServerFixture fx = ServerFixture.linear()) {
            List<String> seen = new ArrayList<>();
            AtomicReference<Boolean> allow = new AtomicReference<>(true);
            HgServerPolicy policy = HgServerPolicy.builder().hooks(HgHooks.builder().onPreTransaction(c -> {
                seen.add(c.env().get("operation") + "/" + c.operation());
                return allow.get();
            }).build()).build();
            HgHttpServer s = anyone(fx, policy).allowBatchedWrites(true).build();
            assertThat(call(s, new Fakes.Req("POST", "/", "cmd=pushkey&namespace=bookmarks&key=a&old=&new=" + NODE)).text()).isEqualTo("1\n");
            assertThat(seen).containsExactly("pushkey/PUSHKEY");
            call(s, new Fakes.Req("POST", "/", "cmd=batch&cmds=pushkey+namespace%3Dbookmarks%2Ckey%3Db%2Cold%3D%2Cnew%3D" + NODE));
            assertThat(seen).containsExactly("pushkey/PUSHKEY", "pushkey/PUSHKEY");
            call(s, new Fakes.Req("GET", "/", "cmd=heads"));
            assertThat(seen).hasSize(2);
            allow.set(false);
            assertThat(call(s, new Fakes.Req("POST", "/", "cmd=pushkey&namespace=bookmarks&key=c&old=&new=" + NODE)).text()).isEqualTo("0\n");
            Fakes.Res up = call(s, new Fakes.Req("POST", "/", "cmd=unbundle&heads=666f726365")
                    .body("HG10UN\0\0\0\0\0\0\0\0\0\0\0\0".getBytes(StandardCharsets.ISO_8859_1)));
            assertThat(up.status).isEqualTo(200);
            assertThat(up.text()).startsWith("0\n").contains("pretxnopen hook failed");
            assertThat(seen).endsWith("unbundle/UNBUNDLE");
            Fakes.Res keys = call(s, new Fakes.Req("GET", "/", "cmd=listkeys&namespace=bookmarks"));
            assertThat(keys.text()).doesNotContain("\tc").contains("a\t").contains("b\t");
        }
    }

    // ---- T-67: HEAD ----

    @Test
    void headAnswersWithoutBody() throws Exception {
        try (ServerFixture fx = ServerFixture.linear(); MiniContainer c = new MiniContainer((req, res) ->
                HgHttpServer.builder(fx.hg, HgServerPolicy.defaults()).enforceWebPermissions(false).build().service(req, res))) {
            RawHttp.Response r = RawHttp.send(c.port(), "HEAD", "/?cmd=heads", List.of(), null);
            assertThat(r.status()).isEqualTo(200);
            assertThat(r.body()).isEmpty();
        }
    }

    // ---- T-2 ----

    @Test
    void oneServerObjectAnswersManyThreads() throws Exception {
        try (ServerFixture fx = ServerFixture.linear()) {
            HgHttpServer s = anyone(fx, HgServerPolicy.defaults()).build();
            ExecutorService pool = Executors.newFixedThreadPool(8);
            try {
                List<Future<Boolean>> fs = new ArrayList<>();
                for (int i = 0; i < 80; i++) {
                    fs.add(pool.submit(() -> {
                        Fakes.Res r = call(s, new Fakes.Req("GET", "/", "cmd=heads"));
                        Fakes.Res b = call(s, new Fakes.Req("GET", "/", "cmd=batch&cmds=heads+%3Bbranchmap+"));
                        return r.status == 200 && r.text().equals(HEADS) && b.status == 200;
                    }));
                }
                for (Future<Boolean> f : fs) {
                    assertThat(f.get(120, TimeUnit.SECONDS)).isTrue();
                }
            } finally {
                pool.shutdownNow();
            }
        }
    }

    // ---- concurrent request permits ----

    @Test
    void anonymousReadsAreLimitedAndOthersAreNot() throws Exception {
        HgEnvironment env = HgEnvironment.builder().limits(HgLimits.builder().maxConcurrentRequests(2)
                .maxConcurrentAnonymousRequests(1).requestGateWait(Duration.ofMillis(300)).build()).build();
        try (ServerFixture fx = ServerFixture.of("W1-linear", ServerFixture.BASE_RC, env)) {
            HgHttpServer s = HgHttpServer.builder(fx.hg, HgServerPolicy.defaults()).enforceWebPermissions(false)
                    .remoteUser(r -> r.getHeader("X-User")).build();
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
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<?> holder = pool.submit(() -> {
                    s.service(new Fakes.Req("GET", "/", "cmd=heads").proxy(), blocked.proxy());
                    return null;
                });
                assertThat(inside.await(20, TimeUnit.SECONDS)).isTrue();
                Fakes.Res busy = call(s, new Fakes.Req("GET", "/", "cmd=heads"));
                assertThat(busy.status).isEqualTo(503);
                assertThat(busy.headers.get("retry-after")).isEqualTo("1");
                Fakes.Res named = call(s, new Fakes.Req("GET", "/", "cmd=heads").header("X-User", "u"));
                assertThat(named.status).as("이름이 있는 요청은 익명 몫이 차도 전체 한도 안에서 받는다").isEqualTo(200);
                Fakes.Res write = call(s, new Fakes.Req("POST", "/", "cmd=pushkey&namespace=bookmarks&key=a&old=&new=" + NODE));
                assertThat(write.status).as("쓰기 요청은 이 한도에 세지 않는다(익명 push 는 막혀 있어 401)").isEqualTo(401);
                release.countDown();
                holder.get(30, TimeUnit.SECONDS);
                assertThat(call(s, new Fakes.Req("GET", "/", "cmd=heads")).status).isEqualTo(200);
            } finally {
                release.countDown();
                pool.shutdownNow();
            }
        }
    }

    // ---- permits for write requests (S06 T-24c) ----

    private static final String PUSHKEY = "cmd=pushkey&namespace=bookmarks&old=&new=" + NODE + "&key=";

    /** Response that stalls while writing, keeping its permit held. */
    private static Fakes.Res stalled(CountDownLatch inside, CountDownLatch release) {
        Fakes.Res res = new Fakes.Res();
        res.sink = new java.io.OutputStream() {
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
        return res;
    }

    @Test
    void writeRequestsHaveTheirOwnLimitAndAreCountedOnlyAfterAuthorization() throws Exception {
        HgEnvironment env = HgEnvironment.builder().limits(HgLimits.builder().maxConcurrentRequests(1)
                .maxConcurrentWriteRequests(2).maxConcurrentAnonymousRequests(1).requestGateWait(Duration.ofMillis(300)).build()).build();
        try (ServerFixture fx = ServerFixture.of("W1-linear", ServerFixture.BASE_RC, env)) {
            HgHttpServer s = HgHttpServer.builder(fx.hg, HgServerPolicy.defaults()).enforceWebPermissions(false)
                    .allowAnonymousPush(true).allowBatchedWrites(true).remoteUser(r -> r.getHeader("X-User")).build();
            CountDownLatch release = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                CountDownLatch first = new CountDownLatch(1);
                Fakes.Res anon = stalled(first, release);
                Future<?> a = pool.submit(() -> {
                    s.service(new Fakes.Req("POST", "/", PUSHKEY + "a").proxy(), anon.proxy());
                    return null;
                });
                assertThat(first.await(20, TimeUnit.SECONDS)).isTrue();
                Fakes.Res anonBusy = call(s, new Fakes.Req("POST", "/", PUSHKEY + "b"));
                assertThat(anonBusy.status).as("익명 쓰기의 몫").isEqualTo(503);
                assertThat(anonBusy.headers.get("retry-after")).isEqualTo("1");

                CountDownLatch second = new CountDownLatch(1);
                Fakes.Res named = stalled(second, release);
                Future<?> n = pool.submit(() -> {
                    s.service(new Fakes.Req("POST", "/", PUSHKEY + "c").header("X-User", "u").proxy(), named.proxy());
                    return null;
                });
                assertThat(second.await(20, TimeUnit.SECONDS)).isTrue();
                Fakes.Res full = call(s, new Fakes.Req("POST", "/", PUSHKEY + "d").header("X-User", "v"));
                assertThat(full.status).as("적용 요청의 전체 몫").isEqualTo(503);
                Fakes.Res batch = call(s, new Fakes.Req("POST", "/", "cmd=batch&cmds=pushkey+namespace%3Dbookmarks%2Ckey%3De%2Cold%3D%2Cnew%3D" + NODE)
                        .header("X-User", "v"));
                assertThat(batch.status).as("쓰기가 든 batch 도 적용 요청").isEqualTo(503);
                assertThat(call(s, new Fakes.Req("GET", "/", "cmd=heads")).status).as("읽기 허가는 따로").isEqualTo(200);
                assertThat(java.nio.file.Files.readString(fx.repo.resolve(".hg/bookmarks"))).as("거절한 쓰기는 적용하지 않음").doesNotContain(" d\n").doesNotContain(" e\n");
                release.countDown();
                a.get(30, TimeUnit.SECONDS);
                n.get(30, TimeUnit.SECONDS);
                assertThat(call(s, new Fakes.Req("POST", "/", PUSHKEY + "f").header("X-User", "v")).status).isEqualTo(200);
            } finally {
                release.countDown();
                pool.shutdownNow();
            }
        }
    }

    // ---- T-10: the servlet position is the repository address ----

    @Test
    void servletPositionIsTheRepositoryAddressWithoutBasePath() throws Exception {
        try (ServerFixture fx = ServerFixture.linear()) {
            HgHttpServer s = anyone(fx, HgServerPolicy.defaults()).build();
            Fakes.Req in = new Fakes.Req("GET", "/ctx/o/n", "cmd=heads");
            in.contextAndServlet[0] = "/ctx";
            in.contextAndServlet[1] = "/o/n";
            assertThat(call(s, in).status).isEqualTo(200);
            Fakes.Req out = new Fakes.Req("GET", "/ctx/o/x", "cmd=heads");
            out.contextAndServlet[0] = "/ctx";
            out.contextAndServlet[1] = "/o/n";
            assertThat(call(s, out).status).isEqualTo(404);
            Fakes.Req with = new Fakes.Req("GET", "/ctx/o/n", "cmd=heads");
            with.contextAndServlet[0] = "/ctx";
            with.contextAndServlet[1] = "/o/n";
            assertThat(call(anyone(fx, HgServerPolicy.defaults()).basePath("/ctx/o/n").build(), with).status).isEqualTo(200);
            assertThat(call(anyone(fx, HgServerPolicy.defaults()).basePath("/other").build(), with).status).isEqualTo(404);
        }
    }

    // ---- hook HG_URL ----

    @Test
    void hookUrlCarriesAddressAndUserOfTheRequest() throws Exception {
        try (ServerFixture fx = ServerFixture.linear()) {
            AtomicReference<String> url = new AtomicReference<>();
            HgServerPolicy policy = HgServerPolicy.builder().hooks(HgHooks.builder().onPrePushkey(c -> {
                url.set(c.env().get("HG_URL"));
                return true;
            }).build()).build();
            HgHttpServer s = HgHttpServer.builder(fx.hg, policy).enforceWebPermissions(false).remoteUser(r -> "ünï user").build();
            Fakes.Req req = new Fakes.Req("POST", "/", "cmd=pushkey&namespace=bookmarks&key=a&old=&new=" + NODE);
            req.remoteAddr = "10.1.2.3";
            assertThat(call(s, req).text()).isEqualTo("1\n");
            assertThat(url.get()).isEqualTo("remote:http:10.1.2.3:%C3%BCn%C3%AF%20user");
        }
    }

    @Test
    void emptyBodyStreamsAreAcceptedForEveryReadCommand() throws Exception {
        try (ServerFixture fx = ServerFixture.linear()) {
            HgHttpServer s = anyone(fx, HgServerPolicy.defaults()).build();
            Fakes.Req r = new Fakes.Req("POST", "/", "cmd=heads").body(new ByteArrayInputStream(new byte[0]));
            assertThat(call(s, r).status).isEqualTo(200);
        }
    }
}
