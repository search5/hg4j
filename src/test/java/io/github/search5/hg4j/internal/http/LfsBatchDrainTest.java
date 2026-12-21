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
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * For a refused LFS batch request, the remaining body is drained only up to 1 MiB (or a smaller body limit) before the response is sent, so a slow client cannot hold the response
 * back. A short body is read to the end.
 */
class LfsBatchDrainTest {
    private static final String RC = "[web]\nallow-push = *\npush_ssl = false\n[extensions]\nlfs =\n";
    private static final long SLACK = 256 << 10; // buffer the parser reads ahead before it refuses

    private static long[] reject(S09Fx fx, int bodyBytes) throws Exception {
        byte[] body = new byte[bodyBytes];
        Arrays.fill(body, (byte) 'x'); // not a JSON object, so 400 at the first character
        Fakes.Req req = new Fakes.Req("POST", "/.git/info/lfs/objects/batch", null)
                .header("Content-Type", "application/vnd.git-lfs+json").header("Accept", "application/vnd.git-lfs+json").body(body);
        Fakes.Res res = new Fakes.Res();
        S06HttpVectorTest.buildServer(fx.hg, java.util.Map.of("enforce", 1L, "anon", 1L)).service(req.proxy(), res.proxy());
        return new long[] {res.status, req.bodyBytesRead};
    }

    @Test
    void aRejectedBatchBodyIsDrainedOnlyUpToOneMiB() throws Exception {
        try (S09Fx fx = S09Fx.start("lfs", RC)) {
            long[] big = reject(fx, 8 << 20);
            assertThat(big[0]).isEqualTo(400);
            assertThat(big[1]).isBetween(1L << 20, (1L << 20) + SLACK);
            long[] small = reject(fx, 300 << 10);
            assertThat(small[0]).isEqualTo(400);
            assertThat(small[1]).isEqualTo(300L << 10);
        }
    }

    @Test
    void theDrainNeverExceedsASmallerBodyLimit() throws Exception {
        try (S09Fx fx = S09Fx.start("lfs", RC, HgLimits.builder().lfsBatchBodyMaxBytes(4 << 20).build())) {
            assertThat(reject(fx, 2 << 20)[1]).isBetween(1L << 20, (1L << 20) + SLACK);
        }
        try (S09Fx fx = S09Fx.start("lfs", RC, HgLimits.builder().lfsBatchBodyMaxBytes(512 << 10).build())) {
            // small limit: the body is not JSON, so it is refused with 400, and the amount drained after the refusal is up to the smaller of the limit and 1 MiB (plus the chunk already being read)
            long[] r = reject(fx, 8 << 20);
            assertThat(r[1]).isLessThanOrEqualTo((1L << 20) + SLACK);
            assertThat(r[1]).as("비우는 양은 min(상한, 1 MiB) 에서 시작해 미리 읽은 버퍼만큼만 더한다").isBetween(512L << 10, (512L << 10) + SLACK);
        }
    }
}
