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
package io.github.search5.hg4j.internal.write;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S16 L-4, L-2 / S14 M-1, M-5: even a single transaction with a very large number of files keeps the number of simultaneously open files to a few
 * dozen, and the heap does not grow in proportion to the file count by a large constant. Runs in a separate JVM ({@link ManyFilesWorker}) apart from
 * the test JVM, with {@code ulimit -n 256} and the given {@code -Xmx}.
 */
class CommitManyFilesHeavyTest {
    /** Upper bound on open files: how many may be added on top of the files the JVM opens from the start (jars on the classpath and so on) (the specification says "a few dozen"). */
    private static final int FD_GROWTH_LIMIT = 80;

    private record Result(long ms, int maxFd, int baseFd, long liveMiB) {}

    private static Result run(String scenario, int files, String xmx) throws Exception {
        Path w = SafeFiles.newTempDir("many-" + scenario);
        try {
            String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c",
                    "ulimit -n 256; exec \"$0\" \"-Xmx" + xmx + "\" -XX:+UseSerialGC \"$5\" -cp \"$1\" " + ManyFilesWorker.class.getName()
                            + " \"$2\" \"$3\" \"$4\"",
                    java, System.getProperty("java.class.path"), scenario, Integer.toString(files), w.toString(),
                    "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"));
            pb.redirectErrorStream(true);
            pb.environment().put("MALLOC_ARENA_MAX", "2");
            Process p = pb.start();
            String result = null;
            StringBuilder all = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    all.append(line).append('\n');
                    if (line.startsWith("RESULT ")) {
                        result = line;
                    }
                }
            }
            assertThat(p.waitFor(30, TimeUnit.MINUTES)).isTrue();
            assertThat(result).as("worker output:\n%s", all).isNotNull();
            assertThat(p.exitValue()).as("worker output:\n%s", all).isZero();
            long ms = Long.parseLong(field(result, "ms"));
            return new Result(ms, Integer.parseInt(field(result, "maxFd")), Integer.parseInt(field(result, "baseFd")),
                    Long.parseLong(field(result, "liveMiB")));
        } finally {
            SafeFiles.deleteTree(w);
        }
    }

    private static String field(String line, String name) {
        for (String f : line.split(" ")) {
            if (f.startsWith(name + "=")) {
                return f.substring(name.length() + 1);
            }
        }
        throw new IllegalArgumentException(name + " in " + line);
    }

    private static void check(String what, Result r) {
        System.out.println(what + ": " + r);
        assertThat(r.maxFd() - r.baseFd()).as("%s: 동시에 열린 파일 수의 증가", what).isLessThanOrEqualTo(FD_GROWTH_LIMIT);
    }

    @Test
    @Tag("heavy")
    void S16_L_4_파일_10만_개를_한_커밋에_담아도_동시에_여는_파일이_수십_개_안이다() throws Exception {
        check("commit 100000 @512m", run("commit", 100_000, "512m"));
    }

    @Test
    @Tag("heavy")
    void S14_M_5_파일_2만_개_커밋은_힙_256m_에서_끝난다() throws Exception {
        check("commit 20000 @256m", run("commit", 20_000, "256m"));
    }

    @Test
    @Tag("heavy")
    void 분리형으로_바뀐_뒤_이어_쓰는_큰_파일이_많은_받기도_동시에_여는_파일이_수십_개_안이다() throws Exception {
        check("splitpull 300 @256m", run("splitpull", 300, "256m"));
    }

    @Test
    @Tag("heavy")
    void 파일_2만_개를_건드리는_병합은_동시에_여는_파일이_수십_개_안이다() throws Exception {
        check("merge 20000 @256m", run("merge", 20_000, "256m"));
    }

    @Test
    @Tag("heavy")
    void 파일_2만_개를_건드리는_graft_는_동시에_여는_파일이_수십_개_안이다() throws Exception {
        check("graft 20000 @256m", run("graft", 20_000, "256m"));
    }

    @Test
    @Tag("heavy")
    void 파일_10만_개를_건드리는_changegroup_을_받아도_동시에_여는_파일이_수십_개_안이다() throws Exception {
        check("pull 100000 @512m", run("pull", 100_000, "512m"));
    }
}
