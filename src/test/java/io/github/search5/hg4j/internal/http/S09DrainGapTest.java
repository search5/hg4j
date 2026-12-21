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

/** S09 L-30(2026-12-06 SP-i 덧붙임) 재감사(2차) ② 공백: 본문을 거절한 뒤 남은 본문을 1 MiB 까지만 읽어 버린다. */
class S09DrainGapTest {
    private static final String BATCH = "/.git/info/lfs/objects/batch";
    private static final String LFSJSON = "application/vnd.git-lfs+json";

    private static Fakes.Req post(int bodyBytes) {
        byte[] body = new byte[bodyBytes];
        java.util.Arrays.fill(body, (byte) ' ');
        byte[] head = "zzz".getBytes(StandardCharsets.UTF_8); // 처음부터 JSON 이 아니어서 곧바로 400
        System.arraycopy(head, 0, body, 0, head.length);
        return new Fakes.Req("POST", BATCH, "").header("Accept", LFSJSON).header("Content-Type", LFSJSON)
                .header("Content-Length", String.valueOf(bodyBytes)).body(new ByteArrayInputStream(body));
    }

    @Test
    void l30aRejectedBatchBodyIsDrainedUpTo1MiBOnly() throws Exception {
        try (S09Fx fx = S09Fx.start("lfs", S09Support.LFS_RC)) {
            HgHttpServer s = S06HttpVectorTest.buildServer(fx.hg, Map.of("enforce", 1L, "anon", 1L));
            // 1 MiB 보다 작게 남으면 끝까지 읽어 버린다
            Fakes.Req small = post(600 * 1024);
            Fakes.Res r1 = new Fakes.Res();
            s.service(small.proxy(), r1.proxy());
            assertThat(r1.status).isEqualTo(400);
            assertThat(small.bodyBytesRead).as("1 MiB 이하는 전부").isEqualTo(600L * 1024);
            // 훨씬 큰 본문은 1 MiB 언저리까지만 읽고 멈춘다(연결을 닫게 한다)
            Fakes.Req big = post(8 << 20);
            Fakes.Res r2 = new Fakes.Res();
            s.service(big.proxy(), r2.proxy());
            assertThat(r2.status).isEqualTo(400);
            assertThat(big.bodyBytesRead).as("1 MiB 를 넘지 않는 만큼만").isLessThanOrEqualTo((1L << 20) + (256L << 10)).isGreaterThan(0);
        }
    }
}
