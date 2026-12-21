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
package io.github.search5.hg4j.internal.lfs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** LFS batch 본문 해석(S09 L-30)의 단위 시험: 값의 모양, 깊이 경계, 크기 상한, 어떤 입력도 던지는 것은 {@code Rejected} 뿐이다. */
class BatchRequestTest {
    private static final String OID = "a".repeat(64);

    private static BatchRequest parse(String s, long max) throws Exception {
        return BatchRequest.parse(new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8)), max);
    }

    private static int rejected(String s, long max) throws IOException {
        try {
            parse(s, max);
            return 0;
        } catch (BatchRequest.Rejected r) {
            return r.status();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void readsOperationAndObjectsInOrderWithDuplicates() throws Exception {
        BatchRequest r = parse("{\"operation\":\"upload\",\"objects\":[{\"oid\":\"" + OID + "\",\"size\":5},{\"size\":7,\"oid\":\"" + OID + "\"}]}", 1 << 20);
        assertThat(r.upload()).isTrue();
        assertThat(r.objects()).containsExactly(new BatchRequest.Item(OID, 5), new BatchRequest.Item(OID, 7));
        assertThat(parse(" {\"operation\":\"download\"} ", 100).objects()).isEmpty();
        assertThat(parse("{\"operation\":\"download\",\"objects\":[{\"oid\":\"" + OID + "\",\"size\":9223372036854775807}]}", 1 << 20)
                .objects().get(0).size()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void nestingIsLimitedToSixtyFourLevels() throws Exception {
        // 최상위 객체가 깊이 1, 그 안의 ref 값이 깊이 2 부터
        String ok = "{\"operation\":\"download\",\"ref\":" + "[".repeat(63) + "]".repeat(63) + "}";
        String deep = "{\"operation\":\"download\",\"ref\":" + "[".repeat(64) + "]".repeat(64) + "}";
        assertThat(rejected(ok, 1 << 20)).isZero();
        assertThat(rejected(deep, 1 << 20)).isEqualTo(400);
        assertThat(rejected("{\"operation\":\"download\",\"ref\":" + "{\"a\":".repeat(100_000), 1L << 30)).isEqualTo(400);
    }

    @Test
    void theByteLimitIsEnforcedWhileReading() throws Exception {
        String body = "{\"operation\":\"download\",\"objects\":[]}" + " ".repeat(100);
        assertThat(rejected(body, body.length())).isZero();
        assertThat(rejected(body, body.length() - 1)).isEqualTo(413);
    }

    @Test
    void malformedInputIsAlwaysAFourHundredAndNeverAnError() throws Exception {
        String[] bad = {"", "x", "{", "{\"operation\"", "{\"operation\":\"download\",\"objects\":[{\"oid\":\"" + OID + "\",\"size\":01}]}",
                "{\"operation\":\"download\",\"objects\":[{\"oid\":\"" + OID + "\",\"size\":1.0}]}",
                "{\"operation\":\"download\",\"x\":tru}", "{\"operation\":\"download\",\"x\":\"a\\q\"}", "{\"operation\":\"download\",\"x\":\"a\nb\"}",
                "{\"operation\":\"download\",\"x\":-}", "{\"operation\":\"download\",\"x\":1.}", "{\"operation\":\"download\",\"x\":1e}",
                "{\"operation\":\"download\"}}"};
        // S09 L-30(2026-12-08): -0 은 0 이다
        assertThat(rejected("{\"operation\":\"download\",\"objects\":[{\"oid\":\"" + OID + "\",\"size\":-0}]}", 1 << 20)).isZero();
        for (String b : bad) {
            assertThat(rejected(b, 1 << 20)).as(b).isEqualTo(400);
        }
        assertThatThrownBy(() -> BatchRequest.parse(new ByteArrayInputStream(new byte[] {'{', (byte) 0xc3, '}'}), 100))
                .isInstanceOf(BatchRequest.Rejected.class);
    }

    /** R3-24: size 의 숫자 꼴과 BOM 은 거절하고, 이스케이프로 쓴 oid 는 값이 같으면 받으며, 중복 키는 뒤의 값이 이긴다(JSON 해석기의 통례). */
    @Test
    void sizeFormsBomEscapesAndDuplicateKeys() throws Exception {
        String pre = "{\"operation\":\"download\",\"objects\":[{\"oid\":\"" + OID + "\",\"size\":";
        for (String size : new String[] {"1e3", "1E3", "10.0", "\"5\"", "+5", "null", "true", "[]", "{}", "1_0", "0x10", "00", "-1"}) {
            assertThat(rejected(pre + size + "}]}", 1 << 20)).as("size=%s", size).isEqualTo(400);
        }
        assertThat(rejected("\uFEFF" + pre + "1}]}", 1 << 20)).as("BOM").isEqualTo(400);
        assertThat(parse(pre + "0}]}", 1 << 20).objects().get(0).size()).isZero();
        String escaped = "\\u0061".repeat(64);
        BatchRequest r = parse("{\"operation\":\"download\",\"objects\":[{\"oid\":\"" + escaped + "\",\"size\":3}]}", 1 << 20);
        assertThat(r.objects().get(0).oid()).isEqualTo(OID);
        BatchRequest dup = parse("{\"operation\":\"download\",\"objects\":[{\"oid\":\"" + OID + "\",\"size\":1,\"size\":2}]}", 1 << 20);
        assertThat(dup.objects().get(0).size()).isEqualTo(2);
    }

    @Test
    void aVeryLongStringValueDoesNotGrowTheHeapAndIsAnInvalidOid() throws Exception {
        String longOid = "b".repeat(5_000_000);
        assertThat(rejected("{\"operation\":\"download\",\"objects\":[{\"oid\":\"" + longOid + "\",\"size\":1}]}", 1 << 30)).isEqualTo(400);
        assertThat(rejected("{\"operation\":\"download\",\"zzz\":\"" + longOid + "\",\"objects\":[]}", 1 << 30)).isZero();
    }
}
