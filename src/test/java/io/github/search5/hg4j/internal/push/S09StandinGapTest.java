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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * S09 G-6, D-16 gap: a push that adds a new {@code .hglf/} file revision holding a malformed standin is rejected as a whole and
 * the repository is left unchanged. Needs a real hg executable ({@code S07Replay.HG}); skipped without it.
 */
class S09StandinGapTest {
    @Test
    void g6d16APushWithAWronglyShapedStandinIsRefusedAsAWholeAndNothingChanges() throws Exception {
        assumeTrue(Files.isExecutable(Path.of(S07Replay.HG)), "hg 가 없다");
        for (String shape : new String[] {"short", "upper", "long", "empty", "path", "ok-shape"}) {
            try (SceneFixture fx = SceneFixture.of("lfile-bad-standin-" + shape, "")) {
                Map<String, Object> before = S07Replay.state(fx.repo);
                PushResponse r = fx.receiver().unbundle(fx.request(0));
                assertThat(r.rejected()).as(shape + ": 모양이 틀리거나 객체가 없는 standin").isTrue();
                assertThat(S07Replay.state(fx.repo)).as(shape).isEqualTo(before);
            }
        }
    }

    @Test
    void g6WithoutTheLargefilesFeatureTheSameBodyIsNotJudgedByStandinShape() throws Exception {
        assumeTrue(Files.isExecutable(Path.of(S07Replay.HG)), "hg 가 없다");
        try (SceneFixture fx = SceneFixture.of("lfile-bad-standin-no-extension", "")) {
            assertThat(fx.receiver().unbundle(fx.request(0)).rejected()).isFalse();
        }
    }
}
