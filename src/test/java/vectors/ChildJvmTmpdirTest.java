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
package vectors;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * 시험이 띄우는 자식 JVM 은 부모의 {@code java.io.tmpdir}({@code build/} 아래)를 물려받아야 한다. zstd-jni 는 네이티브
 * 라이브러리를 임시 폴더에 푸는데, 변경 호출마다 죽이는 시험이 푸는 도중에 자식을 죽이면 그 파일이 남아 {@code /tmp} 에 쌓였다.
 */
class ChildJvmTmpdirTest {
    @Test
    void everyTestSourceThatStartsAJvmPassesTheTemporaryFolder() throws IOException {
        List<String> missing;
        try (Stream<Path> s = Files.walk(Path.of("src/test/java"))) {
            missing = s.filter(p -> p.toString().endsWith(".java") && !p.endsWith("ChildJvmTmpdirTest.java")).filter(p -> {
                String text = read(p);
                return text.contains("\"java.home\"") && !text.contains("-Djava.io.tmpdir=");
            }).map(Path::toString).sorted().toList();
        }
        assertThat(missing).as("-Djava.io.tmpdir 없이 java 를 띄우는 시험 소스").isEmpty();
    }

    private static String read(Path p) {
        try {
            return Files.readString(p, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
