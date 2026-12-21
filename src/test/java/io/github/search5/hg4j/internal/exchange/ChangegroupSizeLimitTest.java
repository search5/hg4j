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
package io.github.search5.hg4j.internal.exchange;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import org.junit.jupiter.api.Test;

/** S04 section 13: a revision too large for the i32 chunk length fails with a size-limit error (public API {@code LIMIT_EXCEEDED}) before anything is written. */
class ChangegroupSizeLimitTest {
    @Test
    void aRevisionThatDoesNotFitInAChunkIsALimitErrorAndWritesNothing() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ChangegroupWriter w = new ChangegroupWriter(out, 2);
        w.startSegment(new Segment(Segment.Kind.CHANGELOG, new byte[0]));
        byte[] n = new byte[20];
        assertThatThrownBy(() -> w.addDelta(n, n, n, n, n, 0, 1L << 31, o -> { }))
                .isInstanceOfSatisfying(BundleException.class,
                        e -> assertThat(e.reason()).isEqualTo(BundleException.Reason.LIMIT));
        assertThat(out.size()).isZero();
    }
}
