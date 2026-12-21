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
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.internal.wire.WireResponse;
import io.github.search5.hg4j.server.LfsServing;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** S06 T-28 and T-29 (a failure after the status was sent must not look like a normal end), plus classification, authorization and delegation of LFS paths (T-38 to T-41). */
class HttpStreamAndLfsRulesTest {
    private static WireResponse failingAfter(int okBytes, boolean runtime) {
        return WireResponse.of(WireResponse.Kind.STREAM, out -> {
            byte[] chunk = new byte[1000];
            java.util.Random random = new java.util.Random(7);
            for (int i = 0; i < okBytes / 1000; i++) {
                random.nextBytes(chunk); // incompressible bytes are needed so the failure happens after the status has been sent
                out.write(chunk);
            }
            if (runtime) {
                throw new IllegalStateException("server side bug");
            }
            throw new IOException("repository read failed");
        });
    }

    private static MiniContainer.Servlet streaming(WireResponse resp, Negotiation.Choice choice) {
        return (req, res) -> {
            StreamReply.Outcome o = StreamReply.write(res, resp, choice, -1, 3, false, false, 8192);
            if (o.failedBeforeCommit()) {
                res.setStatus(500);
                res.setContentLength(0);
                res.getOutputStream().flush();
            }
        };
    }

    @Test
    void failureAfterTheStatusWasSentCutsTheConnectionWithoutTheLastChunk() throws Exception {
        for (String engine : List.of("none", "zlib", "zstd")) {
            Negotiation.Choice choice = new Negotiation.Choice("0.2", engine);
            try (MiniContainer c = new MiniContainer(streaming(failingAfter(500_000, false), choice))) {
                RawHttp.Response r = RawHttp.get(c.port(), "/");
                assertThat(r.status()).as(engine).isEqualTo(200);
                assertThat(r.truncated()).as(engine + ": 마지막 chunk 가 없어야 한다").isTrue();
            }
            try (MiniContainer c = new MiniContainer(streaming(failingAfter(500_000, true), choice))) {
                assertThat(RawHttp.get(c.port(), "/").truncated()).as(engine + " 서버 쪽 버그도 정상 끝으로 보이지 않는다").isTrue();
            }
        }
    }

    @Test
    void failureBeforeAnyByteWasSentAnswersWithACleanStatus() throws Exception {
        try (MiniContainer c = new MiniContainer(streaming(failingAfter(0, false), new Negotiation.Choice("0.1", "zlib")))) {
            RawHttp.Response r = RawHttp.get(c.port(), "/");
            assertThat(r.status()).isEqualTo(500);
            assertThat(r.truncated()).isFalse();
        }
    }

    @Test
    void aCompleteStreamEndsNormallyWithTheLastChunk() throws Exception {
        WireResponse ok = WireResponse.of(WireResponse.Kind.STREAM, out -> out.write("hello".repeat(10000).getBytes(StandardCharsets.US_ASCII)));
        for (Negotiation.Choice choice : List.of(new Negotiation.Choice("0.1", "zlib"), new Negotiation.Choice("0.2", "zstd"),
                new Negotiation.Choice("0.2", "none"), new Negotiation.Choice("0.2", "bzip2"))) {
            try (MiniContainer c = new MiniContainer((req, res) -> StreamReply.write(res, WireResponse.of(WireResponse.Kind.STREAM,
                    out -> out.write("hello".repeat(10000).getBytes(StandardCharsets.US_ASCII))), choice, -1, 3, false, false, 8192))) {
                RawHttp.Response r = RawHttp.get(c.port(), "/");
                assertThat(r.status()).isEqualTo(200);
                assertThat(r.truncated()).as(choice.toString()).isFalse();
                assertThat(r.header("content-type")).isEqualTo(choice.contentType());
            }
        }
        assertThat(ok.kind()).isEqualTo(WireResponse.Kind.STREAM);
    }

    // ---- LFS paths ----

    /** Fake serving that records the delegation interface calls. */
    private static final class Recorder implements LfsEndpoint {
        final List<String> calls = new ArrayList<>();

        @Override
        public void serve(Call call) throws IOException {
            calls.add((call.batch() ? "batch" : "object:" + call.oid()) + ":" + call.request().getMethod() + ":" + call.user());
            call.response().setStatus(204);
            call.response().setContentLength(0);
            call.response().getOutputStream().flush();
        }
    }

    private static HttpWire wire(ServerFixture fx, Recorder rec, boolean enforce, boolean anonPush, LfsServing lfs, boolean serverRo,
            String base) {
        HttpWire.Settings s = new HttpWire.Settings();
        s.enforce = enforce;
        s.allowAnonymousPush = anonPush;
        s.lfs = lfs;
        s.basePath = base;
        s.lfsEndpoint = rec;
        s.remoteUser = r -> r.getHeader("X-User");
        return new HttpWire(fx.repo, fx.hg.environment(), HgHooks.builder().build(), serverRo, s);
    }

    private static int status(HttpWire w, Fakes.Req req) throws IOException {
        Fakes.Res res = new Fakes.Res();
        w.service(req.proxy(), res.proxy());
        return res.status;
    }

    private static final String OBJ = "/o/p/.hg/lfs/objects/fa2c8cc4f28176bbeed4b736df569a34c79cd3723e9ec42f9674b4d46ac6b8b8";
    private static final String BATCH = "/o/p/.git/info/lfs/objects/batch";

    @Test
    void lfsRequestsAreClassifiedAuthorizedAndDelegated() throws Exception {
        try (ServerFixture fx = ServerFixture.linear()) {
            Recorder rec = new Recorder();
            HttpWire w = wire(fx, rec, false, false, LfsServing.ENABLED, false, "o/p");
            assertThat(status(w, new Fakes.Req("POST", BATCH, null))).as("batch 는 읽기: 익명도 된다").isEqualTo(204);
            assertThat(status(w, new Fakes.Req("GET", OBJ, null))).isEqualTo(204);
            assertThat(status(w, new Fakes.Req("PUT", OBJ, null))).as("객체 PUT 은 쓰기: 익명 push 는 막혀 있다").isEqualTo(401);
            assertThat(status(w, new Fakes.Req("PUT", OBJ, null).header("X-User", "u"))).isEqualTo(204);
            assertThat(status(w, new Fakes.Req("HEAD", OBJ, null))).isEqualTo(405);
            assertThat(status(w, new Fakes.Req("POST", OBJ, null))).isEqualTo(405);
            assertThat(status(w, new Fakes.Req("GET", BATCH, null))).isEqualTo(405);
            assertThat(status(w, new Fakes.Req("GET", "/o/p/.git/info/lfs/locks", null))).isEqualTo(404);
            assertThat(status(w, new Fakes.Req("GET", OBJ, "cmd=heads"))).as("T-13(d)").isEqualTo(400);
            assertThat(status(w, new Fakes.Req("POST", BATCH, "cmd"))).isEqualTo(400);
            assertThat(rec.calls).containsExactly("batch:POST:null", "object:fa2c8cc4f28176bbeed4b736df569a34c79cd3723e9ec42f9674b4d46ac6b8b8:GET:null",
                    "object:fa2c8cc4f28176bbeed4b736df569a34c79cd3723e9ec42f9674b4d46ac6b8b8:PUT:u");
        }
    }

    @Test
    void lfsIsOffWhenDisabledOrWhenTheRepositoryDoesNotUseIt() throws Exception {
        try (ServerFixture fx = ServerFixture.linear()) {
            Recorder rec = new Recorder();
            assertThat(status(wire(fx, rec, false, true, LfsServing.DISABLED, false, "o/p"), new Fakes.Req("POST", BATCH, null))).isEqualTo(404);
            assertThat(status(wire(fx, rec, false, true, LfsServing.FOLLOW_CONFIG, false, "o/p"), new Fakes.Req("POST", BATCH, null)))
                    .as("lfs 확장도 요구도 없는 저장소").isEqualTo(404);
            assertThat(rec.calls).isEmpty();
        }
        try (ServerFixture fx = ServerFixture.of("W1-linear", ServerFixture.BASE_RC + "[extensions]\nlfs =\n")) {
            Recorder rec = new Recorder();
            assertThat(status(wire(fx, rec, false, true, LfsServing.FOLLOW_CONFIG, false, "o/p"), new Fakes.Req("POST", BATCH, null))).isEqualTo(204);
        }
        try (ServerFixture fx = ServerFixture.of("W1-linear", ServerFixture.BASE_RC + "[extensions]\nlfs =\n[experimental]\nlfs.serve = false\n")) {
            Recorder rec = new Recorder();
            assertThat(status(wire(fx, rec, false, true, LfsServing.FOLLOW_CONFIG, false, "o/p"), new Fakes.Req("POST", BATCH, null))).isEqualTo(404);
        }
    }

    @Test
    void lfsWritesFollowReadOnlyAndWebPermissions() throws Exception {
        try (ServerFixture fx = ServerFixture.of("W1-linear", "[web]\nallow-push = u\npush_ssl = false\ndeny_read = blocked\n")) {
            Recorder rec = new Recorder();
            HttpWire ro = wire(fx, rec, false, true, LfsServing.ENABLED, true, "o/p");
            assertThat(status(ro, new Fakes.Req("PUT", OBJ, null).header("X-User", "u"))).isEqualTo(403);
            assertThat(status(ro, new Fakes.Req("GET", OBJ, null))).isEqualTo(204);
            HttpWire enforce = wire(fx, rec, true, true, LfsServing.ENABLED, false, "o/p");
            assertThat(status(enforce, new Fakes.Req("PUT", OBJ, null).header("X-User", "u"))).isEqualTo(204);
            assertThat(status(enforce, new Fakes.Req("PUT", OBJ, null).header("X-User", "other"))).isEqualTo(401);
            assertThat(status(enforce, new Fakes.Req("GET", OBJ, null).header("X-User", "blocked"))).isEqualTo(401);
            assertThat(status(enforce, new Fakes.Req("POST", BATCH, null).header("X-User", "u"))).isEqualTo(204);
        }
    }

    @Test
    void withoutACustomEndpointTheBuiltInServingAnswers() throws Exception {
        try (ServerFixture fx = ServerFixture.linear()) {
            HttpWire.Settings s = new HttpWire.Settings();
            s.enforce = false;
            s.lfs = LfsServing.ENABLED;
            HttpWire w = new HttpWire(fx.repo, fx.hg.environment(), HgHooks.builder().build(), false, s);
            assertThat(status(w, new Fakes.Req("POST", "/.git/info/lfs/objects/batch", null))).as("내장 서빙: Content-Type 이 없으면 415")
                    .isEqualTo(415);
            assertThat(Set.of(1)).isNotEmpty();
            HgEnvironment unused = fx.hg.environment();
            assertThat(unused).isNotNull();
        }
    }
}
