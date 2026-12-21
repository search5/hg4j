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
package io.github.search5.hg4j.internal.common;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 보관의 파일 시스템 확인(S16 P-6b)의 판정: 이름 규칙이 모르는 철자라도 파일 시스템에서 {@code .hg} 와 같은 항목이면 참이다. 접는
 * 파일 시스템 대신 hard link 로 "다른 철자가 같은 항목"을 만든다.
 */
class FileIdentityTest {
    @TempDir
    Path dir;

    @Test
    void anotherNameOfTheSameEntryAsDotHgIsDetected() throws Exception {
        assertThat(FileIdentity.isDotHg(dir, "other")).isFalse();
        Files.writeString(dir.resolve(".hg"), "x");
        Files.createLink(dir.resolve("other"), dir.resolve(".hg"));
        Files.writeString(dir.resolve("unrelated"), "x");
        Files.createSymbolicLink(dir.resolve("link"), Path.of(".hg"));
        assertThat(FileIdentity.isDotHg(dir, "other")).isTrue();
        assertThat(FileIdentity.isDotHg(dir, "unrelated")).isFalse();
        assertThat(FileIdentity.isDotHg(dir, "missing")).isFalse();
        assertThat(FileIdentity.isDotHg(dir, "link")).isFalse(); // 링크는 따라가지 않는다
    }
}
