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
package io.github.search5.hg4j.internal.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** S03 C-2a: the entry separator of {@code HGRCPATH} is {@code ;} on Windows. */
class HgrcPathSeparatorTest {
    @Test
    void splitsByPlatformSeparator() {
        assertThat(ConfigLoader.rcItems("C:\\a\\x.rc;D:\\b", true)).containsExactly("C:\\a\\x.rc", "D:\\b");
        assertThat(ConfigLoader.rcItems("/a:/b::", false)).containsExactly("/a", "/b");
        assertThat(ConfigLoader.rcItems("", true)).isEmpty();
    }
}
