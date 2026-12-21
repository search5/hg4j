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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * NOTICE 의 "Run-time dependencies" 표가 제품 runtimeClasspath(전이 의존 포함)와 이름과 판까지 같은지 검사한다.
 * 의존을 더하거나 판을 올리고 NOTICE 를 고치지 않으면 이 시험이 실패한다. 정보는 build.gradle.kts 가 시험 JVM 에 시스템 속성으로 준다.
 */
class NoticeDependencyTest {
    private static final Pattern ROW = Pattern.compile("^([A-Za-z0-9_.-]+:[A-Za-z0-9_.-]+)\\s+(\\S+)\\s{2,}\\S.*$");

    private static Map<String, String> noticeTable() throws Exception {
        Path notice = Path.of(System.getProperty("hg4j.notice.file"));
        Map<String, String> rows = new TreeMap<>();
        boolean inTable = false;
        for (String line : Files.readAllLines(notice)) {
            if (line.startsWith("Component ")) {
                inTable = true;
                continue;
            }
            if (!inTable) {
                continue;
            }
            if (line.startsWith("Dependencies that are not part")) {
                break;
            }
            Matcher m = ROW.matcher(line);
            if (m.matches()) {
                assertThat(rows.put(m.group(1), m.group(2))).as("NOTICE 에 같은 의존이 두 번: %s", m.group(1)).isNull();
            }
        }
        return rows;
    }

    private static Map<String, String> runtime() {
        Map<String, String> deps = new TreeMap<>();
        for (String d : System.getProperty("hg4j.runtime.deps").split(",")) {
            String[] p = d.split(":");
            assertThat(p).as(d).hasSize(3);
            deps.put(p[0] + ":" + p[1], p[2]);
        }
        return deps;
    }

    @Test
    void noticeListsEveryRuntimeDependencyWithTheSameVersion() throws Exception {
        Map<String, String> table = noticeTable();
        Map<String, String> deps = runtime();
        assertThat(deps).as("runtimeClasspath 가 비어 있으면 점검이 헛돈다").isNotEmpty();
        assertThat(table).as("NOTICE 의 의존 표(이름과 판)가 runtimeClasspath 와 같아야 한다: 의존을 더하거나 판을 올렸으면 NOTICE 를 고칠 것")
                .isEqualTo(deps);
    }

    @Test
    void servletApiIsNotOnTheRuntimeClasspath() {
        assertThat(runtime()).as("jakarta.servlet-api 는 compileOnly 라 NOTICE 의 런타임 표에 없다").doesNotContainKey("jakarta.servlet:jakarta.servlet-api");
        assertThat(Arrays.asList(System.getProperty("hg4j.runtime.deps").split(","))).noneMatch(d -> d.startsWith("org.junit"));
    }
}
