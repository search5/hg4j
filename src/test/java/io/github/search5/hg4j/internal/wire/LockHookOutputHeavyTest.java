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
package io.github.search5.hg4j.internal.wire;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** S03 H-17a, S07 R-105: when a lock hook (prewlock, prelock) of a write request produces large output, the request is rejected without accumulating it in the heap (-Xmx256m). */
@Tag("heavy")
class LockHookOutputHeavyTest {
    @Test
    void pushkeyWithHugeLockHookOutputIsRefusedAndChangesNothing() throws Exception {
        for (String hook : new String[] {"prewlock", "prelock"}) {
            try (WireFixture f = WireFixture.of("W1-linear", "[hooks]\n" + hook + ".big = head -c 629145600 /dev/zero\n")) {
                String node = new String(f.call(WireRequest.Transport.SSH, "heads").data(), StandardCharsets.US_ASCII).trim()
                        .split(" ")[0];
                var got = f.call(WireRequest.Transport.SSH, "pushkey", "namespace", "bookmarks", "key", "big", "old", "", "new", node);
                assertThat(got.kind()).as(hook).isEqualTo("text"); // a lock-hook rejection answers with 0 and text (S03 8.5, audit B1b)
                assertThat(f.text(f.call(WireRequest.Transport.SSH, "listkeys", "namespace", "bookmarks"))).doesNotContain("big");
            }
        }
    }
}
