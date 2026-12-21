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
 * 거절하는 LFS batch 요청의 남은 몸통은 1 MiB(또는 더 작은 본문 상한)까지만 버리며 읽고 답한다(느린 클라이언트가 응답을
 * 붙잡지 못하게). 짧은 몸통은 끝까지 읽는다.
 */
class LfsBatchDrainTest {
    private static final String RC = "[web]\nallow-push = *\npush_ssl = false\n[extensions]\nlfs =\n";
    private static final long SLACK = 256 << 10; // 해석기가 거절하기 전에 미리 읽는 버퍼

    private static long[] reject(S09Fx fx, int bodyBytes) throws Exception {
        byte[] body = new byte[bodyBytes];
        Arrays.fill(body, (byte) 'x'); // JSON 객체가 아니므로 첫 글자에서 400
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
            // 상한이 작을 때: 본문이 JSON 이 아니라 400 으로 거절하고, 거절 뒤 비우는 양은 상한과 1 MiB 중 작은 값까지(읽던 조각만큼 더)
            long[] r = reject(fx, 8 << 20);
            assertThat(r[1]).isLessThanOrEqualTo((1L << 20) + SLACK);
            assertThat(r[1]).as("비우는 양은 min(상한, 1 MiB) 에서 시작해 미리 읽은 버퍼만큼만 더한다").isBetween(512L << 10, (512L << 10) + SLACK);
        }
    }
}
