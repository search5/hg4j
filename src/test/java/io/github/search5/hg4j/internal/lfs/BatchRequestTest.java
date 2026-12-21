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

/** Unit tests for parsing an LFS batch body (S09 L-30): value shapes, the nesting-depth boundary and the size limit; whatever the input, the only exception thrown is {@code Rejected}. */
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
        // The top-level object is depth 1, so the value of its ref member starts at depth 2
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
        // S09 L-30: -0 is accepted as 0
        assertThat(rejected("{\"operation\":\"download\",\"objects\":[{\"oid\":\"" + OID + "\",\"size\":-0}]}", 1 << 20)).isZero();
        for (String b : bad) {
            assertThat(rejected(b, 1 << 20)).as(b).isEqualTo(400);
        }
        assertThatThrownBy(() -> BatchRequest.parse(new ByteArrayInputStream(new byte[] {'{', (byte) 0xc3, '}'}), 100))
                .isInstanceOf(BatchRequest.Rejected.class);
    }

    /** R3-24: malformed number forms for size and a BOM are rejected, an oid written with escapes is accepted when its value is the same, and for a duplicate key the later value wins (the usual JSON parser behavior). */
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
