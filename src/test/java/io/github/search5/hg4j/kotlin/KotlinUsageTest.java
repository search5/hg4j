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
 * Kotlin usage test (V25): the seven examples Flow01 to Flow07 in {@code docs/stubs-kotlin-check} are compiled with the Kotlin
 * compiler (Gradle task {@code compileKotlinCheck}, warnings treated as errors). This test then checks the list of check names
 * that {@code KotlinUsageRunner} in {@code src/kotlinCheck/kotlin} reports after running them against a real repository. From
 * Kotlin the checks use the public API's {@code OnceOnly} proxy, self-typed generics, sealed types, enums, records, functional
 * interfaces (SAM) and nullability annotations. Kotlin is not on the test classpath, so the compiled classes and the Kotlin
 * standard library are loaded through a separate class loader whose parent is the test class loader, which makes the hg4j
 * classes the same ones. Needs the system properties {@code hg4j.kotlin.classes} and {@code hg4j.kotlin.stdlib} from the Gradle
 * test task.
 */
class KotlinUsageTest {
    /** Kotlin code can use the public API against a real repository; every named check in the runner passes. */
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
