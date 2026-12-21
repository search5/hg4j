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

import io.github.search5.hg4j.server.HgHttpServer;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** S09 L-30: after a request body is rejected, the server drains at most 1 MiB of the remaining body before closing the connection. */
class S09DrainGapTest {
    private static final String BATCH = "/.git/info/lfs/objects/batch";
    private static final String LFSJSON = "application/vnd.git-lfs+json";

    private static Fakes.Req post(int bodyBytes) {
        byte[] body = new byte[bodyBytes];
        java.util.Arrays.fill(body, (byte) ' ');
        byte[] head = "zzz".getBytes(StandardCharsets.UTF_8); // not JSON from the first byte, so the answer is an immediate 400
        System.arraycopy(head, 0, body, 0, head.length);
        return new Fakes.Req("POST", BATCH, "").header("Accept", LFSJSON).header("Content-Type", LFSJSON)
                .header("Content-Length", String.valueOf(bodyBytes)).body(new ByteArrayInputStream(body));
    }

    @Test
    void l30aRejectedBatchBodyIsDrainedUpTo1MiBOnly() throws Exception {
        try (S09Fx fx = S09Fx.start("lfs", S09Support.LFS_RC)) {
            HgHttpServer s = S06HttpVectorTest.buildServer(fx.hg, Map.of("enforce", 1L, "anon", 1L));
            // A remainder below 1 MiB is read to the end
            Fakes.Req small = post(600 * 1024);
            Fakes.Res r1 = new Fakes.Res();
            s.service(small.proxy(), r1.proxy());
            assertThat(r1.status).isEqualTo(400);
            assertThat(small.bodyBytesRead).as("1 MiB 이하는 전부").isEqualTo(600L * 1024);
            // A much larger body is read only up to about 1 MiB, then the server stops and the connection is closed
            Fakes.Req big = post(8 << 20);
            Fakes.Res r2 = new Fakes.Res();
            s.service(big.proxy(), r2.proxy());
            assertThat(r2.status).isEqualTo(400);
            assertThat(big.bodyBytesRead).as("1 MiB 를 넘지 않는 만큼만").isLessThanOrEqualTo((1L << 20) + (256L << 10)).isGreaterThan(0);
        }
    }
}
