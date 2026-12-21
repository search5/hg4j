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

import io.github.search5.hg4j.HgLimits;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import vectors.Json;

/** Implementation tests for S09 section 6 (the LFS HTTP server): boundaries and additions the reference leaves unspecified, such as the batch body, size limits, chunked bodies, the cache and concurrent PUTs. */
class S09LfsHttpRulesTest {
    private static final String BATCH = "/.git/info/lfs/objects/batch";
    private static final String LFSJSON = "application/vnd.git-lfs+json";
    private static final byte[] A = "hello lfs text file\n".getBytes(StandardCharsets.UTF_8);
    private static final byte[] NEW = "a new object body\n".getBytes(StandardCharsets.UTF_8);

    private static String objUrl(String oid) {
        return "/.hg/lfs/objects/" + oid;
    }

    private static RawHttp.Response batch(int port, String body) throws Exception {
        return batch(port, body.getBytes(StandardCharsets.UTF_8));
    }

    private static RawHttp.Response batch(int port, byte[] body) throws Exception {
        return RawHttp.send(port, "POST", BATCH, List.<String[]>of(new String[] {"Accept", LFSJSON}, new String[] {"Content-Type", LFSJSON}), body);
    }

    private static RawHttp.Response put(int port, String oid, byte[] body) throws Exception {
        return RawHttp.send(port, "PUT", objUrl(oid), List.<String[]>of(new String[] {"Content-Type", "application/octet-stream"}), body);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> json(RawHttp.Response r) {
        return (Map<String, Object>) Json.parse(new String(r.body(), StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------------ batch request validation

    @Test
    void batchRequestChecks() throws Exception {
        try (S09Fx fx = S09Fx.start("lfs", S09Support.LFS_RC)) {
            String ok = "{\"operation\":\"download\",\"objects\":[]}";
            assertThat(batch(fx.port(), ok).status()).isEqualTo(200);
            assertThat(RawHttp.send(fx.port(), "POST", BATCH, List.<String[]>of(new String[] {"Accept", LFSJSON},
                    new String[] {"Content-Type", LFSJSON + "; charset=utf-8"}), ok.getBytes()).status()).as("매개 허용").isEqualTo(200);
            assertThat(RawHttp.send(fx.port(), "POST", BATCH, List.<String[]>of(new String[] {"Accept", LFSJSON}), ok.getBytes()).status())
                    .as("Content-Type 없음").isEqualTo(415);
            assertThat(RawHttp.send(fx.port(), "POST", BATCH, List.<String[]>of(new String[] {"Accept", LFSJSON},
                    new String[] {"Content-Type", "application/json"}), ok.getBytes()).status()).isEqualTo(415);
            for (String accept : new String[] {"*/*", LFSJSON + "; charset=utf-8", LFSJSON + ", text/plain", "application/json"}) {
                assertThat(RawHttp.send(fx.port(), "POST", BATCH, List.<String[]>of(new String[] {"Accept", accept},
                        new String[] {"Content-Type", LFSJSON}), ok.getBytes()).status()).as(accept).isEqualTo(406);
            }
            assertThat(RawHttp.send(fx.port(), "POST", BATCH, List.<String[]>of(new String[] {"Content-Type", LFSJSON}), ok.getBytes()).status())
                    .as("Accept 없음").isEqualTo(406);
            assertThat(batch(fx.port(), "{\"operation\":\"download\",\"transfers\":[\"basic\",\"x\"],\"objects\":[]}").status()).isEqualTo(200);
            assertThat(batch(fx.port(), "{\"operation\":\"download\",\"transfers\":[\"tus\"],\"objects\":[]}").status()).isEqualTo(400);
            assertThat(batch(fx.port(), "{\"operation\":\"download\",\"transfers\":[],\"objects\":[]}").status()).isEqualTo(400);
            for (String op : new String[] {"\"Download\"", "\"UPLOAD\"", "\"delete\"", "1", "null"}) {
                assertThat(batch(fx.port(), "{\"operation\":" + op + ",\"objects\":[]}").status()).as(op).isEqualTo(400);
            }
            assertThat(batch(fx.port(), "{\"objects\":[]}").status()).as("operation 없음").isEqualTo(400);
            RawHttp.Response noObjects = batch(fx.port(), "{\"operation\":\"upload\"}");
            assertThat(noObjects.status()).as("objects 없음은 빈 목록").isEqualTo(200);
            assertThat(json(noObjects)).containsEntry("objects", List.of());
            assertThat(batch(fx.port(), "{\"operation\":\"download\",\"ref\":{\"name\":\"x\"},\"hash_algo\":\"sha256\",\"zzz\":[1],\"objects\":[]}")
                    .status()).as("그 밖의 키는 무시").isEqualTo(200);
            assertThat(RawHttp.send(fx.port(), "PUT", BATCH, List.<String[]>of(new String[] {"Accept", LFSJSON}, new String[] {"Content-Type", LFSJSON}),
                    ok.getBytes()).status()).isEqualTo(405);
        }
    }

    @Test
    void malformedBatchBodiesAreCleanlyRejectedAndNeverServerErrors() throws Exception {
        String goodOid = S09Support.oid(A);
        List<String> bad = new ArrayList<>(List.of("", "not json", "[]", "\"x\"", "123", "null", "{\"operation\":\"download\",\"objects\":{}}",
                "{\"operation\":\"download\",\"objects\":[1]}", "{\"operation\":\"download\",\"objects\":[[]]}",
                "{\"operation\":\"download\",\"objects\":[{\"size\":1}]}",
                "{\"operation\":\"download\",\"objects\":[{\"oid\":\"" + goodOid + "\"}]}",
                "{\"operation\":\"download\",\"objects\":[{\"oid\":\"" + goodOid.toUpperCase() + "\",\"size\":1}]}",
                "{\"operation\":\"download\",\"objects\":[{\"oid\":\"" + goodOid.substring(1) + "\",\"size\":1}]}",
                "{\"operation\":\"download\",\"objects\":[{\"oid\":\"../../../requires" + "0".repeat(47) + "\",\"size\":1}]}",
                "{\"operation\":\"download\",\"objects\":[{\"oid\":\"" + goodOid + "\",\"size\":-1}]}",
                "{\"operation\":\"download\",\"objects\":[{\"oid\":\"" + goodOid + "\",\"size\":1.5}]}",
                "{\"operation\":\"download\",\"objects\":[{\"oid\":\"" + goodOid + "\",\"size\":1e3}]}",
                "{\"operation\":\"download\",\"objects\":[{\"oid\":\"" + goodOid + "\",\"size\":9223372036854775808}]}",
                "{\"operation\":\"download\",\"objects\":[{\"oid\":\"" + goodOid + "\",\"size\":\"1\"}]}",
                "{\"operation\":\"download\",\"objects\":[{\"oid\":7,\"size\":1}]}", "{\"operation\":\"download\",\"transfers\":\"basic\",\"objects\":[]}",
                "{\"operation\":\"download\",\"objects\":[]} trailing", "{\"operation\":\"download\",\"objects\":[],}"));
        try (S09Fx fx = S09Fx.start("lfs", S09Support.LFS_RC)) {
            String before = S06Scenes.stateHash(fx.repo);
            for (String b : bad) {
                int st = batch(fx.port(), b).status();
                assertThat(st).as(b).isIn(400, 422);
            }
            assertThat(batch(fx.port(), new byte[] {'{', '"', 'o', 'p', (byte) 0xff, (byte) 0xfe, '"', ':', '1', '}'}).status())
                    .as("UTF-8 이 아닌 본문").isIn(400, 422);
            assertThat(batch(fx.port(), "{\"operation\":\"download\",\"objects\":[{\"oid\":\"" + goodOid + "\",\"size\":9223372036854775807}]}")
                    .status()).as("2^63-1 은 허용").isEqualTo(200);
            assertThat(S06Scenes.stateHash(fx.repo)).isEqualTo(before);
        }
    }

    @Test
    void deeplyNestedBodiesAreRejectedWithoutOverflowingTheParser() throws Exception {
        try (S09Fx fx = S09Fx.start("lfs", S09Support.LFS_RC)) {
            for (int depth : new int[] {70, 100_000, 8_000_000}) {
                String body = "{\"operation\":\"download\",\"ref\":" + "[".repeat(depth) + "]".repeat(depth) + ",\"objects\":[]}";
                assertThat(batch(fx.port(), body).status()).as("깊이 " + depth).isEqualTo(400);
            }
            String ok = "{\"operation\":\"download\",\"ref\":" + "[".repeat(60) + "]".repeat(60) + ",\"objects\":[]}";
            assertThat(batch(fx.port(), ok).status()).as("깊이 60 은 허용").isEqualTo(200);
            assertThat(batch(fx.port(), "[".repeat(5_000_000)).status()).isEqualTo(400);
            assertThat(batch(fx.port(), "{\"operation\":\"download\",\"objects\":[]}").status()).as("서버는 계속 동작").isEqualTo(200);
        }
    }

    @Test
    void batchBodyLimitIsAnswered413AndCanBeChangedByTheApplication() throws Exception {
        HgLimits small = HgLimits.builder().lfsBatchBodyMaxBytes(2048).build();
        try (S09Fx fx = S09Fx.start("lfs", S09Support.LFS_RC, small)) {
            StringBuilder sb = new StringBuilder("{\"operation\":\"download\",\"objects\":[");
            for (int i = 0; i < 10; i++) {
                sb.append(i > 0 ? "," : "").append("{\"oid\":\"").append(String.format("%064x", i)).append("\",\"size\":1}");
            }
            sb.append("]}");
            assertThat(sb.length()).isLessThan(2048);
            assertThat(batch(fx.port(), sb.toString()).status()).isEqualTo(200);
            String big = sb + " ".repeat(2100);
            assertThat(batch(fx.port(), big).status()).as("상한 초과").isEqualTo(413);
            assertThat(batch(fx.port(), sb.toString()).status()).as("거절 뒤에도 서버는 동작").isEqualTo(200);
        }
    }

    @Test
    void theDefaultBatchBodyLimitIs32MiB() throws Exception {
        try (S09Fx fx = S09Fx.start("lfs", S09Support.LFS_RC)) {
            byte[] big = new byte[(32 << 20) + 1];
            java.util.Arrays.fill(big, (byte) ' ');
            byte[] head = "{\"operation\":\"download\",\"objects\":[]}".getBytes(StandardCharsets.UTF_8);
            System.arraycopy(head, 0, big, 0, head.length);
            assertThat(batch(fx.port(), big).status()).isEqualTo(413);
            byte[] fits = java.util.Arrays.copyOf(big, 32 << 20);
            assertThat(batch(fx.port(), fits).status()).as("정확히 32 MiB 는 통과").isEqualTo(200);
        }
    }

    @Test
    void twoHundredThousandObjectsAndOneHundredThousandRepeatsAreAnswered() throws Exception {
        try (S09Fx fx = S09Fx.start("lfs", S09Support.LFS_RC)) {
            StringBuilder sb = new StringBuilder("{\"operation\":\"download\",\"objects\":[");
            for (int i = 0; i < 200_000; i++) {
                sb.append(i > 0 ? "," : "").append("{\"oid\":\"").append(String.format("%064x", i)).append("\",\"size\":1}");
            }
            sb.append("]}");
            assertThat(sb.length()).as("기본 상한 32 MiB 안").isLessThan(32 << 20);
            RawHttp.Response r = batch(fx.port(), sb.toString());
            assertThat(r.status()).isEqualTo(200);
            assertThat((List<?>) json(r).get("objects")).hasSize(200_000);

            // The same oid 100,000 times: the hash is verified once and the response keeps the duplicates as sent (L-26a)
            String oid = S09Support.oid(A);
            StringBuilder rep = new StringBuilder("{\"operation\":\"download\",\"objects\":[");
            for (int i = 0; i < 100_000; i++) {
                rep.append(i > 0 ? "," : "").append("{\"oid\":\"").append(oid).append("\",\"size\":20}");
            }
            rep.append("]}");
            long t0 = System.nanoTime();
            r = batch(fx.port(), rep.toString());
            assertThat(r.status()).isEqualTo(200);
            assertThat((List<?>) json(r).get("objects")).hasSize(100_000);
            assertThat((System.nanoTime() - t0) / 1_000_000_000L).as("초").isLessThan(60);
        }
    }

    // ------------------------------------------------------------------ batch content

    @Test
    void batchContentRules() throws Exception {
        try (S09Fx fx = S09Fx.start("lfs", S09Support.LFS_RC)) {
            String have = S09Support.oid(A);
            String none = S09Support.oid(NEW);
            Instant lo = Instant.now().plusSeconds(9 * 60);
            RawHttp.Response r = RawHttp.send(fx.port(), "POST", BATCH, List.<String[]>of(new String[] {"Accept", LFSJSON},
                    new String[] {"Content-Type", LFSJSON}, new String[] {"Authorization", "Basic YTpi"}),
                    ("{\"operation\":\"upload\",\"objects\":[{\"oid\":\"" + have + "\",\"size\":999},{\"oid\":\"" + none + "\",\"size\":18},"
                            + "{\"oid\":\"" + none + "\",\"size\":18}]}").getBytes());
            assertThat(r.status()).isEqualTo(200);
            assertThat(r.header("content-type")).startsWith(LFSJSON);
            List<?> objs = (List<?>) json(r).get("objects");
            assertThat(objs).hasSize(3);
            @SuppressWarnings("unchecked") Map<String, Object> first = (Map<String, Object>) objs.get(0);
            assertThat(first.get("size")).as("요청 값 그대로").isEqualTo(999L);
            assertThat(first).doesNotContainKey("actions").doesNotContainKey("error");
            Map<?, ?> up = (Map<?, ?>) ((Map<?, ?>) ((Map<?, ?>) objs.get(1)).get("actions")).get("upload");
            assertThat((String) up.get("href")).isEqualTo("http://127.0.0.1:" + fx.port() + "/.hg/lfs/objects/" + none);
            @SuppressWarnings("unchecked") Map<String, Object> hdr = (Map<String, Object>) up.get("header");
            assertThat(hdr).containsEntry("Accept", "application/vnd.git-lfs").containsEntry("Authorization", "Basic YTpi");
            String exp = (String) up.get("expires_at");
            assertThat(exp).matches("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\dZ");
            Instant t = Instant.parse(exp);
            assertThat(t).as("UTC 로 10분 뒤(D-2)").isAfter(lo.minusSeconds(5)).isBefore(Instant.now().plusSeconds(11 * 60));
            assertThat(objs.get(2)).isEqualTo(objs.get(1));
        }
    }

    /**
     * {@code lfsBatchVerifyMaxBytes} caps the total bytes of objects whose hash one batch may compute; the default is
     * unlimited. An object that would exceed the cap gets its own {@code error} (code 429) while the response as a whole
     * stays 200. Missing objects and repeats of an oid already seen do not count against the budget.
     */
    @Test
    void batchVerifyBudgetAnswersAPerObjectErrorOnceExceeded() throws Exception {
        String have = S09Support.oid(A);
        String second = S09Support.oid(NEW);
        String absent = S09Support.oid("never stored".getBytes(StandardCharsets.UTF_8));
        String body = "{\"operation\":\"download\",\"objects\":[{\"oid\":\"" + have + "\",\"size\":20},{\"oid\":\"" + have + "\",\"size\":20},"
                + "{\"oid\":\"" + absent + "\",\"size\":1},{\"oid\":\"" + second + "\",\"size\":18}]}";
        HgLimits tight = HgLimits.builder().lfsBatchVerifyMaxBytes(30L).build();
        assertThat(HgLimits.builder().build().lfsBatchVerifyMaxBytes()).as("기본은 제한 없음").isNull();
        assertThat(tight.lfsBatchVerifyMaxBytes()).isEqualTo(30L);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> HgLimits.builder().lfsBatchVerifyMaxBytes(0L).build())
                .isInstanceOf(IllegalArgumentException.class);
        for (HgLimits limits : new HgLimits[] {HgLimits.builder().build(), tight}) {
            try (S09Fx fx = S09Fx.start("lfs", S09Support.LFS_RC, limits)) {
                assertThat(put(fx.port(), second, NEW).status()).isIn(200, 201);
                RawHttp.Response r = batch(fx.port(), body);
                assertThat(r.status()).isEqualTo(200);
                List<?> objs = (List<?>) json(r).get("objects");
                assertThat(objs).hasSize(4);
                @SuppressWarnings("unchecked") Map<String, Object> last = (Map<String, Object>) objs.get(3);
                @SuppressWarnings("unchecked") Map<String, Object> firstObj = (Map<String, Object>) objs.get(0);
                @SuppressWarnings("unchecked") Map<String, Object> absentObj = (Map<String, Object>) objs.get(2);
                assertThat(objs.get(1)).as("같은 oid 는 값을 다시 치르지 않음").isEqualTo(objs.get(0));
                assertThat(absentObj.get("error")).as("없는 객체는 404").isNotNull();
                if (limits.lfsBatchVerifyMaxBytes() == null) {
                    assertThat(last).containsKey("actions").doesNotContainKey("error");
                } else {
                    assertThat(firstObj).containsKey("actions");
                    assertThat(last).doesNotContainKey("actions");
                    assertThat(((Map<?, ?>) last.get("error")).get("code")).isEqualTo(429L);
                    assertThat(((Map<?, ?>) last.get("error")).get("message")).isEqualTo("The batch verification limit was exceeded");
                }
            }
        }
    }

    /** L-26b: a smaller object after one that exceeded the cap is still answered if it fits in the remaining budget, and the {@code upload} operation also verifies the hash of an existing object, so the same cap applies to it. */
    @Test
    void batchVerifyBudgetStillServesASmallerObjectAndAppliesToUpload() throws Exception {
        byte[] tiny = "tiny\n".getBytes(StandardCharsets.UTF_8);
        String have = S09Support.oid(A);
        String second = S09Support.oid(NEW);
        String small = S09Support.oid(tiny);
        String objects = "\"objects\":[{\"oid\":\"" + have + "\",\"size\":20},{\"oid\":\"" + second + "\",\"size\":18},{\"oid\":\"" + small
                + "\",\"size\":5}]}";
        try (S09Fx fx = S09Fx.start("lfs", S09Support.LFS_RC, HgLimits.builder().lfsBatchVerifyMaxBytes(30L).build())) {
            assertThat(put(fx.port(), second, NEW).status()).isIn(200, 201);
            assertThat(put(fx.port(), small, tiny).status()).isIn(200, 201);
            List<?> down = (List<?>) json(batch(fx.port(), "{\"operation\":\"download\"," + objects)).get("objects");
            assertThat((Map<?, ?>) down.get(0)).extracting(m -> m.containsKey("actions")).isEqualTo(true);
            assertThat((Map<?, ?>) down.get(1)).extracting(m -> m.containsKey("error")).isEqualTo(true);
            assertThat((Map<?, ?>) down.get(2)).extracting(m -> m.containsKey("actions")).isEqualTo(true);
            List<?> up = (List<?>) json(batch(fx.port(), "{\"operation\":\"upload\"," + objects)).get("objects");
            assertThat(up).hasSize(3);
            assertThat(up.stream().map(o -> ((Map<?, ?>) o).containsKey("error")).toList()).containsExactly(false, true, false);
        }
    }

    // ------------------------------------------------------------------ GET

    @Test
    void getRules() throws Exception {
        try (S09Fx fx = S09Fx.start("lfs", S09Support.LFS_RC)) {
            String have = S09Support.oid(A);
            RawHttp.Response r = RawHttp.get(fx.port(), objUrl(have), "Range", "bytes=0-3");
            assertThat(r.status()).as("Range 는 무시하고 전체").isEqualTo(200);
            assertThat(r.body()).isEqualTo(A);
            assertThat(r.header("content-type")).isEqualTo("application/octet-stream");
            assertThat(r.header("content-length")).isEqualTo("20");
            assertThat(RawHttp.get(fx.port(), objUrl(S09Support.oid(NEW))).status()).as("없는 객체").isEqualTo(404);
            for (String bad : new String[] {have.toUpperCase(), have.substring(2), have + "0", "..%2F..%2Frequires", "%2e%2e"}) {
                assertThat(RawHttp.get(fx.port(), objUrl(bad)).status()).as(bad).isIn(400, 404);
            }
            Files.writeString(S09Support.objectFile(fx.repo, have), "damaged\n");
            RawHttp.Response c = RawHttp.get(fx.port(), objUrl(have));
            assertThat(c.status()).isEqualTo(422);
            assertThat(c.body()).isEmpty();
        }
    }

    // ------------------------------------------------------------------ PUT

    @Test
    void putStoresVerifiesAndRepairs() throws Exception {
        try (S09Fx fx = S09Fx.start("lfs", S09Support.LFS_RC)) {
            String oid = S09Support.oid(NEW);
            Path file = S09Support.objectFile(fx.repo, oid);
            assertThat(put(fx.port(), oid, NEW).status()).isEqualTo(201);
            assertThat(Files.readAllBytes(file)).isEqualTo(NEW);
            assertThat(put(fx.port(), oid, NEW).status()).as("이미 있는 객체").isEqualTo(200);
            RawHttp.Response wrong = put(fx.port(), oid, "other body.....\n".getBytes());
            assertThat(wrong.status()).isEqualTo(422);
            assertThat(Files.readAllBytes(file)).as("있던 객체는 그대로").isEqualTo(NEW);
            Files.writeString(file, "damaged\n");
            assertThat(put(fx.port(), oid, NEW).status()).as("손상된 객체를 맞는 본문으로 바꿈").isEqualTo(200);
            assertThat(Files.readAllBytes(file)).isEqualTo(NEW);
            assertThat(put(fx.port(), S09Support.oid(new byte[0]), new byte[0]).status()).as("빈 객체").isEqualTo(201);
            assertThat(S09Support.strays(fx.repo.resolve(".hg/store/lfs/objects"))).isEmpty();
            assertThat(put(fx.port(), "ABC", NEW).status()).isIn(400, 404);
        }
    }

    @Test
    void chunkedPutIsAcceptedAndALengthlessNonChunkedPutIsRejected() throws Exception {
        try (S09Fx fx = S09Fx.start("lfs", S09Support.LFS_RC)) {
            String oid = S09Support.oid(NEW);
            ByteArrayOutputStream chunked = new ByteArrayOutputStream();
            chunked.writeBytes("5\r\n".getBytes());
            chunked.writeBytes(java.util.Arrays.copyOfRange(NEW, 0, 5));
            chunked.writeBytes(("\r\n" + Integer.toHexString(NEW.length - 5) + "\r\n").getBytes());
            chunked.writeBytes(java.util.Arrays.copyOfRange(NEW, 5, NEW.length));
            chunked.writeBytes("\r\n0\r\n\r\n".getBytes());
            RawHttp.Response r = RawHttp.send(fx.port(), "PUT", objUrl(oid), List.<String[]>of(new String[] {"Transfer-Encoding", "chunked"}), chunked.toByteArray());
            assertThat(r.status()).isEqualTo(201);
            assertThat(Files.readAllBytes(S09Support.objectFile(fx.repo, oid))).isEqualTo(NEW);
            String o2 = S09Support.oid("zzz".getBytes());
            RawHttp.Response none = S09Support.raw(fx.port(), "PUT " + objUrl(o2) + " HTTP/1.1", null);
            assertThat(none.status()).isIn(400, 411, 422);
            assertThat(Files.exists(S09Support.objectFile(fx.repo, o2))).isFalse();
        }
    }

    @Test
    void putSizeLimitAnswers413WithoutReadingOrStoring() throws Exception {
        HgLimits lim = HgLimits.builder().uploadObjectMaxBytes(100L).build();
        try (S09Fx fx = S09Fx.start("lfs", S09Support.LFS_RC, lim)) {
            byte[] big = new byte[101];
            java.util.Arrays.fill(big, (byte) 'x');
            String oid = S09Support.oid(big);
            // A declared length above the limit gets 413 without reading the body: the server answers even when no body is sent and only the write side is closed
            RawHttp.Response r = S09Support.raw(fx.port(), "PUT " + objUrl(oid) + " HTTP/1.1\r\nContent-Length: 101", null);
            assertThat(r.status()).isEqualTo(413);
            assertThat(put(fx.port(), oid, big).status()).isEqualTo(413);
            // A chunked body stops being read the moment the amount read exceeds the limit
            ByteArrayOutputStream chunked = new ByteArrayOutputStream();
            for (int i = 0; i < 3; i++) {
                chunked.writeBytes("32\r\n".getBytes());
                chunked.writeBytes(java.util.Arrays.copyOf(big, 0x32));
                chunked.writeBytes("\r\n".getBytes());
            }
            chunked.writeBytes("0\r\n\r\n".getBytes());
            assertThat(RawHttp.send(fx.port(), "PUT", objUrl(oid), List.<String[]>of(new String[] {"Transfer-Encoding", "chunked"}), chunked.toByteArray())
                    .status()).isEqualTo(413);
            assertThat(Files.exists(S09Support.objectFile(fx.repo, oid))).isFalse();
            assertThat(S09Support.strays(fx.repo.resolve(".hg/store/lfs/objects"))).isEmpty();
            byte[] small = java.util.Arrays.copyOf(big, 100);
            assertThat(put(fx.port(), S09Support.oid(small), small).status()).as("상한 이하").isEqualTo(201);
            assertThat(put(fx.port(), oid, "x".getBytes()).status()).as("상한 이하여도 해시 검사").isEqualTo(422);
        }
    }

    @Test
    void aBodyLongerThanItsDeclaredLengthIsCutAtTheLength() throws Exception {
        try (S09Fx fx = S09Fx.start("lfs", S09Support.LFS_RC)) {
            String oid = S09Support.oid(NEW);
            byte[] longer = new byte[NEW.length + 5];
            System.arraycopy(NEW, 0, longer, 0, NEW.length);
            System.arraycopy("extra".getBytes(), 0, longer, NEW.length, 5);
            RawHttp.Response r = S09Support.raw(fx.port(), "PUT " + objUrl(oid) + " HTTP/1.1\r\nContent-Length: " + NEW.length, longer);
            assertThat(r.status()).as("선언한 길이만 읽는다").isEqualTo(201);
            assertThat(Files.readAllBytes(S09Support.objectFile(fx.repo, oid))).isEqualTo(NEW);
        }
    }

    @Test
    void aBodyCutShortStoresNothing() throws Exception {
        try (S09Fx fx = S09Fx.start("lfs", S09Support.LFS_RC)) {
            String oid = S09Support.oid(NEW);
            RawHttp.Response r = S09Support.raw(fx.port(), "PUT " + objUrl(oid) + " HTTP/1.1\r\nContent-Length: 18", "a new obj".getBytes());
            assertThat(r.status()).isNotEqualTo(201).isNotEqualTo(200);
            assertThat(Files.exists(S09Support.objectFile(fx.repo, oid))).isFalse();
            assertThat(S09Support.strays(fx.repo.resolve(".hg/store/lfs/objects"))).isEmpty();
            assertThat(put(fx.port(), oid, NEW).status()).as("그 뒤에도 같은 객체를 올릴 수 있다").isEqualTo(201);
        }
    }

    @Test
    void aWriteFailureAnswersServerErrorAndLeavesNothing() throws Exception {
        try (S09Fx fx = S09Fx.start("lfs", S09Support.LFS_RC)) {
            Path objects = fx.repo.resolve(".hg/store/lfs/objects");
            assertThat(objects.toFile().setWritable(false)).isTrue();
            try {
                String oid = S09Support.oid(NEW);
                RawHttp.Response r = put(fx.port(), oid, NEW);
                assertThat(r.status()).isBetween(500, 599);
                assertThat(Files.exists(S09Support.objectFile(fx.repo, oid))).isFalse();
            } finally {
                assertThat(objects.toFile().setWritable(true)).isTrue();
            }
            assertThat(S09Support.strays(objects)).isEmpty();
        }
    }

    @Test
    void putAndBatchWorkWithAJournalPresent() throws Exception {
        try (S09Fx fx = S09Fx.start("lfs", S09Support.LFS_RC)) {
            Files.writeString(fx.repo.resolve(".hg/store/journal"), "leftover\n");
            String oid = S09Support.oid(NEW);
            assertThat(put(fx.port(), oid, NEW).status()).isEqualTo(201);
            assertThat(batch(fx.port(), "{\"operation\":\"download\",\"objects\":[{\"oid\":\"" + oid + "\",\"size\":18}]}").status()).isEqualTo(200);
            assertThat(RawHttp.get(fx.port(), objUrl(oid)).status()).isEqualTo(200);
        }
    }

    @Test
    void concurrentPutsOfTheSameObjectDoNotHurtEachOtherAndReadersNeverSeeATornObject() throws Exception {
        byte[] content = new byte[3 << 20];
        new java.util.Random(7).nextBytes(content);
        String oid = S09Support.oid(content);
        try (S09Fx fx = S09Fx.start("lfs", S09Support.LFS_RC)) {
            ExecutorService pool = Executors.newFixedThreadPool(8);
            List<Future<Integer>> puts = new ArrayList<>();
            List<Future<String>> gets = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                puts.add(pool.submit(() -> put(fx.port(), oid, content).status()));
            }
            for (int i = 0; i < 6; i++) {
                gets.add(pool.submit(() -> {
                    RawHttp.Response r = RawHttp.get(fx.port(), objUrl(oid));
                    if (r.status() == 200) {
                        return r.header("content-length").equals(String.valueOf(r.body().length)) && S09Support.oid(r.body()).equals(oid)
                                && !r.truncated() ? "ok" : "torn";
                    }
                    return r.status() == 404 ? "ok" : "status " + r.status();
                }));
            }
            for (Future<Integer> f : puts) {
                assertThat(f.get(60, TimeUnit.SECONDS)).isIn(200, 201);
            }
            for (Future<String> f : gets) {
                assertThat(f.get(60, TimeUnit.SECONDS)).isEqualTo("ok");
            }
            pool.shutdown();
            assertThat(Files.readAllBytes(S09Support.objectFile(fx.repo, oid))).isEqualTo(content);
            assertThat(S09Support.strays(fx.repo.resolve(".hg/store/lfs/objects"))).isEmpty();
        }
    }

    // ------------------------------------------------------------------ user cache

    private static String cacheRc(boolean enabled) {
        return S09Support.LFS_RC.replace("lfs.disableusercache = true", "lfs.disableusercache = " + !enabled) + "[lfs]\nusercache = {usercache}\n";
    }

    private static void putCache(S09Fx fx, byte[] content, boolean corrupt) throws Exception {
        String oid = S09Support.oid(content);
        Path p = fx.work.resolve("usercache").resolve(oid.substring(0, 2)).resolve(oid.substring(2));
        Files.createDirectories(p.getParent());
        Files.write(p, corrupt ? "damaged\n".getBytes() : content);
    }

    @Test
    void theUserCacheIsOffByDefaultAndNeverLinkedByReads() throws Exception {
        String oid = S09Support.oid(NEW);
        // Default (off): an object that exists only in a cache elsewhere is never served
        try (S09Fx fx = S09Fx.start("lfs", cacheRc(false))) {
            putCache(fx, NEW, false);
            assertThat(RawHttp.get(fx.port(), objUrl(oid)).status()).isEqualTo(404);
            RawHttp.Response b = batch(fx.port(), "{\"operation\":\"download\",\"objects\":[{\"oid\":\"" + oid + "\",\"size\":18}]}");
            assertThat(String.valueOf(json(b).get("objects"))).contains("404");
        }
        // On: the object is served straight from the cache and nothing is written to the repository, so it works even on a repository made read-only
        try (S09Fx fx = S09Fx.start("lfs", cacheRc(true))) {
            putCache(fx, NEW, false);
            String before = S06Scenes.stateHash(fx.repo);
            S09Fx.makeWritable(fx.repo);
            try (var w = Files.walk(fx.repo.resolve(".hg"))) {
                for (Path p : (Iterable<Path>) w::iterator) {
                    p.toFile().setWritable(false);
                }
            }
            long mtime = Files.getLastModifiedTime(fx.repo.resolve(".hg/store/lfs/objects")).toMillis();
            try {
                RawHttp.Response g = RawHttp.get(fx.port(), objUrl(oid));
                assertThat(g.status()).isEqualTo(200);
                assertThat(g.body()).isEqualTo(NEW);
                RawHttp.Response b = batch(fx.port(), "{\"operation\":\"download\",\"objects\":[{\"oid\":\"" + oid + "\",\"size\":18}]}");
                assertThat(String.valueOf(json(b).get("objects"))).contains("download");
                RawHttp.Response u = batch(fx.port(), "{\"operation\":\"upload\",\"objects\":[{\"oid\":\"" + oid + "\",\"size\":18}]}");
                assertThat(String.valueOf(json(u).get("objects"))).doesNotContain("upload");
            } finally {
                S09Fx.makeWritable(fx.repo);
            }
            assertThat(S06Scenes.stateHash(fx.repo)).isEqualTo(before);
            assertThat(Files.getLastModifiedTime(fx.repo.resolve(".hg/store/lfs/objects")).toMillis()).isEqualTo(mtime);
            assertThat(Files.exists(S09Support.objectFile(fx.repo, oid))).isFalse();
        }
        // A corrupt object present only in the cache of a server with the cache enabled yields 422
        try (S09Fx fx = S09Fx.start("lfs", cacheRc(true))) {
            putCache(fx, NEW, true);
            assertThat(RawHttp.get(fx.port(), objUrl(oid)).status()).isEqualTo(422);
            RawHttp.Response b = batch(fx.port(), "{\"operation\":\"download\",\"objects\":[{\"oid\":\"" + oid + "\",\"size\":18}]}");
            assertThat(String.valueOf(json(b).get("objects"))).contains("422");
            RawHttp.Response u = batch(fx.port(), "{\"operation\":\"upload\",\"objects\":[{\"oid\":\"" + oid + "\",\"size\":18}]}");
            assertThat(String.valueOf(json(u).get("objects"))).contains("upload");
        }
    }

    @Test
    void putLinksIntoTheCacheWhenItIsEnabled() throws Exception {
        try (S09Fx fx = S09Fx.start("lfs", cacheRc(true))) {
            String oid = S09Support.oid(NEW);
            assertThat(put(fx.port(), oid, NEW).status()).isEqualTo(201);
            Path cached = fx.work.resolve("usercache").resolve(oid.substring(0, 2)).resolve(oid.substring(2));
            assertThat(Files.readAllBytes(cached)).isEqualTo(NEW);
            assertThat(Files.isSameFile(cached, S09Support.objectFile(fx.repo, oid))).as("하드 링크").isTrue();
        }
        try (S09Fx fx = S09Fx.start("lfs", cacheRc(false))) {
            String oid = S09Support.oid(NEW);
            assertThat(put(fx.port(), oid, NEW).status()).isEqualTo(201);
            assertThat(Files.exists(fx.work.resolve("usercache"))).isFalse();
        }
    }

    @Test
    void sizeAndLengthChecksComeBeforeThePreTransactionHook() throws Exception {
        HgLimits lim = HgLimits.builder().uploadObjectMaxBytes(100L).build();
        try (S09Fx fx = S09Fx.start("lfs", S09Support.LFS_RC, lim,
                hg -> S06HttpVectorTest.buildServer(hg, Map.of("enforce", 1L, "anon", 1L, "pretx", "deny")))) {
            String oid = S09Support.oid(NEW);
            assertThat(S09Support.raw(fx.port(), "PUT " + objUrl(oid) + " HTTP/1.1", null).status()).as("길이 없음").isEqualTo(411);
            assertThat(S09Support.raw(fx.port(), "PUT " + objUrl(oid) + " HTTP/1.1\r\nContent-Length: 101", null).status()).as("상한 초과").isEqualTo(413);
            assertThat(put(fx.port(), oid, NEW).status()).as("그 밖에는 훅이 거절").isEqualTo(403);
        }
    }

    @Test
    void aBatchBodyCutShortIsAClientErrorNotAServerError() throws Exception {
        try (S09Fx fx = S09Fx.start("lfs", S09Support.LFS_RC)) {
            RawHttp.Response r = S09Support.raw(fx.port(), "POST " + BATCH + " HTTP/1.1\r\nAccept: " + LFSJSON + "\r\nContent-Type: " + LFSJSON
                    + "\r\nContent-Length: 100", "{\"operation\":".getBytes());
            assertThat(r.status()).isIn(400, 0);
            assertThat(batch(fx.port(), "{\"operation\":\"download\"}").status()).isEqualTo(200);
        }
    }

    /** An I/O error while reading the body (the connection ends before a declared chunk length is satisfied) must give 400, not 500. A body with a declared Content-Length treats an early end as a normal end, so only the chunked path raises this error. */
    @Test
    void aBatchBodyCutInsideAChunkAnswersExactly400() throws Exception {
        try (S09Fx fx = S09Fx.start("lfs", S09Support.LFS_RC)) {
            RawHttp.Response r = S09Support.raw(fx.port(), "POST " + BATCH + " HTTP/1.1\r\nAccept: " + LFSJSON + "\r\nContent-Type: " + LFSJSON
                    + "\r\nTransfer-Encoding: chunked", "64\r\n{\"operation\":".getBytes());
            assertThat(r.status()).as("읽던 본문이 끊기면 클라이언트 오류").isEqualTo(400);
            assertThat(batch(fx.port(), "{\"operation\":\"download\"}").status()).isEqualTo(200);
        }
    }
}
