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
package io.github.search5.hg4j.kotlin;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Kotlin 사용 시험(V25): {@code docs/stubs-kotlin-check} 의 예시 7개(Flow01~Flow07)를 Kotlin 컴파일러로 컴파일({@code compileKotlinCheck}, 경고도 오류)하고,
 * {@code src/kotlinCheck/kotlin} 의 {@code KotlinUsageRunner} 가 실제 저장소 위에서 실행한 확인 이름 목록을 본다. 공개 API 의 {@code OnceOnly}
 * Proxy, 자기 형 제네릭, sealed, 열거형, record, 함수형 인터페이스(SAM), 널 허용 표기를 Kotlin 에서 쓴다. Kotlin 은 test classpath 에
 * 없으므로 별도 클래스 로더로 읽는다(부모는 시험 클래스 로더라 hg4j 클래스는 같은 것).
 */
class KotlinUsageTest {
    @Test
    void kotlinRunsTheUsageExamplesAgainstARealRepository() throws Exception {
        String classes = System.getProperty("hg4j.kotlin.classes");
        String stdlib = System.getProperty("hg4j.kotlin.stdlib");
        assertThat(classes).as("Gradle 의 test 작업이 주는 속성").isNotNull();
        List<URL> urls = new ArrayList<>();
        urls.add(new File(classes).toURI().toURL());
        for (String j : stdlib.split(File.pathSeparator)) {
            urls.add(new File(j).toURI().toURL());
        }
        Path dir = SafeFiles.newTempDir("kotlin-usage");
        try (URLClassLoader loader = new URLClassLoader(urls.toArray(new URL[0]), getClass().getClassLoader())) {
            Class<?> runner = loader.loadClass("check.KotlinUsageRunner");
            Method run = runner.getMethod("run", Path.class);
            Object instance = runner.getField("INSTANCE").get(null);
            @SuppressWarnings("unchecked")
            List<String> passed = (List<String>) run.invoke(instance, dir);
            assertThat(passed).containsExactly(
                    "init-open-tip-inspect", "commit-and-read", "tags-and-resolve", "once-only-proxy", "self-typed-generics",
                    "sealed-record-enum", "sam-conversions", "nullability", "cursor-and-sequence", "error-classes",
                    "merge-and-graft", "server-sam");
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
