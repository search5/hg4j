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
package io.github.search5.hg4j.internal.hooks;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.OutputStream;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** H-17a: a request whose hook writes 600 MiB is streamed to the output on {@code -Xmx256m} without collecting the output on the heap. */
@Tag("heavy")
class HookOutputHeavyTest {
    @Test
    void 훅_출력_600MiB_를_힙_256MiB_에서_흘려_보낸다() throws Exception {
        long size = 600L * 1024 * 1024;
        try (HookFixture f = new HookFixture()) {
            HookRunner r = f.runner("[hooks]\npretxnchangegroup.a = head -c " + size + " /dev/zero\n"
                    + "pretxnchangegroup.b = echo after\n");
            long[] count = new long[1];
            OutputStream counting = new OutputStream() {
                @Override
                public void write(int b) {
                    count[0]++;
                }

                @Override
                public void write(byte[] b, int off, int len) {
                    count[0] += len;
                }
            };
            HookResult res = r.run("pretxnchangegroup", Map.of(), null, counting);
            assertThat(res.rejected()).isFalse();
            assertThat(count[0]).isEqualTo(size + "after\n".length());
            assertThat(Runtime.getRuntime().maxMemory()).isLessThanOrEqualTo(300L * 1024 * 1024);
        }
    }

    @Test
    void 보낼_곳이_끊긴_채_600MiB_를_써도_훅은_끝까지_돌고_다음_사후_훅이_돈다() throws Exception {
        long size = 600L * 1024 * 1024;
        try (HookFixture f = new HookFixture()) {
            HookRunner r = f.runner("[hooks]\nchangegroup.a = head -c " + size + " /dev/zero\nchangegroup.b = echo after\n");
            OutputStream broken = new OutputStream() {
                @Override
                public void write(int b) throws java.io.IOException {
                    throw new java.io.IOException("끊김");
                }
            };
            HookResult res = r.run("changegroup", Map.of(), null, broken);
            assertThat(res.ran()).containsExactly("changegroup.a", "changegroup.b");
        }
    }
}
