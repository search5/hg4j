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
package io.github.search5.hg4j.gate;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Checks that the distribution jar carries LICENSE, NOTICE and the full text of the dependency licenses (licenses/) in META-INF, and
 * that the index in NOTICE matches the files in licenses/ with none missing.
 */
class NoticeLicenseBundleTest {
    private static final Path PROJECT = Path.of(System.getProperty("hg4j.notice.file")).getParent();
    private static final Pattern REF = Pattern.compile("(?<![A-Za-z0-9_./-])licenses/([A-Za-z0-9_.-]*[A-Za-z0-9])");

    private static Set<String> licenseFiles() throws IOException {
        try (Stream<Path> files = Files.list(PROJECT.resolve("licenses"))) {
            Set<String> names = new TreeSet<>();
            files.forEach(f -> names.add(f.getFileName().toString()));
            return names;
        }
    }

    @Test
    void noticeIndexesExactlyTheBundledLicenseTexts() throws IOException {
        Set<String> referenced = new TreeSet<>();
        Matcher m = REF.matcher(Files.readString(PROJECT.resolve("NOTICE")));
        while (m.find()) {
            referenced.add(m.group(1));
        }
        assertThat(licenseFiles()).isNotEmpty().isEqualTo(referenced);
    }

    @Test
    void everyRuntimeDependencyHasAnIndexLine() throws IOException {
        String notice = Files.readString(PROJECT.resolve("NOTICE"), StandardCharsets.UTF_8);
        for (String dep : System.getProperty("hg4j.runtime.deps").split(",")) {
            String artifact = dep.split(":")[1];
            assertThat(notice.lines().anyMatch(l -> l.startsWith(artifact + " ") && l.contains("licenses/")))
                    .as("NOTICE 의 라이선스 전문 색인에 %s 줄이 있어야 한다", artifact).isTrue();
        }
    }

    @Test
    void jarCarriesLicenseNoticeAndDependencyLicenses() throws IOException {
        try (JarFile jar = new JarFile(System.getProperty("hg4j.jar.file"))) {
            assertSame(jar, "META-INF/LICENSE", PROJECT.resolve("LICENSE"));
            assertSame(jar, "META-INF/NOTICE", PROJECT.resolve("NOTICE"));
            for (String name : licenseFiles()) {
                assertSame(jar, "META-INF/licenses/" + name, PROJECT.resolve("licenses").resolve(name));
            }
        }
    }

    private static void assertSame(JarFile jar, String entryName, Path source) throws IOException {
        JarEntry entry = jar.getJarEntry(entryName);
        assertThat(entry).as(entryName).isNotNull();
        try (InputStream in = jar.getInputStream(entry)) {
            assertThat(in.readAllBytes()).as(entryName).isEqualTo(Files.readAllBytes(source));
        }
    }
}
