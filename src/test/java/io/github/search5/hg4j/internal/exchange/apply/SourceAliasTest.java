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
package io.github.search5.hg4j.internal.exchange.apply;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** S10 B-50a remote edge cases: only the source side is percent-decoded; the alias side is never decoded. */
class SourceAliasTest {
    private static boolean same(String alias, String source) {
        return SourceAlias.matches(alias, SourceAlias.remoteKey(source), Path.of("/repo"));
    }

    @Test
    void 원본의_host_경로_사용자는_풀어서_견준다() {
        assertThat(same("http://127.0.0.1:80/", "http://127.0.0%2E1:80/")).isTrue();
        assertThat(same("ssh://h/r", "ssh://h/%72")).isTrue();
        assertThat(same("ssh://u@h/r", "ssh://%75@h/r")).isTrue();
    }

    @Test
    void 부호가_든_별칭은_어떤_원본과도_같지_않다() {
        assertThat(same("ssh://h/%72", "ssh://h/%72")).isFalse();
        assertThat(same("ssh://h/%72", "ssh://h/r")).isFalse();
        assertThat(same("http://h/r#f", "http://h/r")).isFalse();
    }

    @Test
    void ssh_의_글자_차이와_경로_없는_원본() {
        assertThat(same("ssh://h/", "ssh://h")).isTrue();
        assertThat(same("ssh://h", "ssh://h")).isFalse();
        for (String other : new String[] {"ssh://h:22/r", "ssh://u@h/r", "ssh://H/r", "ssh://h//r", "ssh://h/r/", "ssh://h/r?q"}) {
            assertThat(same("ssh://h/r", other)).as(other).isFalse();
        }
        assertThat(same("https://[::1]/", "https://[::1]")).isTrue();
        assertThat(same("http://h:80/", "http://h:080/")).isFalse();
    }
}
