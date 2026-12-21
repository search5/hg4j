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
package io.github.search5.hg4j.internal.push;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgLimits;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Push reception honors the environment's {@code HgLimits} (S07 R-105, R-106; S04 D-10): with a tiny limit the request is
 * rejected and the repository is left untouched, while the same request is applied under the default limits. The exact-limit
 * boundary is covered by the read-layer test {@code ExchangeLimitsWiringTest}.
 */
class PushLimitsTest {
    private static void rejectedWith(HgLimits limits, String why) throws Exception {
        try (SceneFixture fx = SceneFixture.of("rc-ff", "")) {
            fx.limits = limits;
            Map<String, Object> before = S07Replay.state(fx.repo);
            PushResponse r = fx.receiver().unbundle(fx.request(0));
            assertThat(r.rejected()).as(why).isTrue();
            assertThat(S07Replay.state(fx.repo)).as(why + " 저장소 불변").isEqualTo(before);
        }
    }

    @Test
    void 기본_한도에서는_같은_요청이_반영된다() throws Exception {
        try (SceneFixture fx = SceneFixture.of("rc-ff", "")) {
            fx.limits = HgLimits.builder().build();
            PushResponse r = fx.receiver().unbundle(fx.request(0));
            assertThat(r.rejected()).isFalse();
        }
    }

    @Test
    void partCountMax_가_낮으면_거절한다() throws Exception {
        rejectedWith(HgLimits.builder().partCountMax(1).build(), "partCountMax");
    }

    @Test
    void memoryPartMaxBytes_가_낮으면_거절한다() throws Exception {
        rejectedWith(HgLimits.builder().memoryPartMaxBytes(1).build(), "memoryPartMaxBytes");
    }

    @Test
    void inflatedMaxBytes_가_낮으면_거절한다() throws Exception {
        rejectedWith(HgLimits.builder().inflatedMaxBytes(1L).build(), "inflatedMaxBytes");
    }

    @Test
    void revisionMaxBytes_가_낮으면_거절한다() throws Exception {
        rejectedWith(HgLimits.builder().revisionMaxBytes(1L).build(), "revisionMaxBytes");
    }

    @Test
    void 거절_글에_한도_이름이_아닌_일반_글만_실린다() throws Exception {
        try (SceneFixture fx = SceneFixture.of("rc-ff", "")) {
            fx.limits = HgLimits.builder().inflatedMaxBytes(1L).build();
            PushResponse r = fx.receiver().unbundle(fx.request(0));
            assertThat(r.rejected()).isTrue();
            assertThat(new String(r.bodyBytes(), StandardCharsets.UTF_8)).doesNotContain(fx.repo.toString());
        }
    }
}
