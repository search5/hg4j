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

import io.github.search5.hg4j.api.S16SceneBench;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S16 9.2 표의 큰 저장소 장면(T9.2-2~6). 개정이 5만이거나 파일이 10만인 장면은 몇 분에서 십몇
 * 분 걸려 270절에 직접 잰 값을 두고(같은 도구 {@link S16SceneBench} 로 개정 약 5만 병합 이력 656초 만들기, 병합 242 ms 등), 이 시험은 표의 힙
 * 으로 줄인 크기를 돌려 같은 합격 조건(끝남, 힙 부족 없음, 디스크 임시 0)을 고정한다:
 * <ul>
 * <li>big-merge-graph(512m): 개정 약 1만의 병합 이력에서 오래 떨어진 두 head 의 병합, squash, graft 가 끝나고 {@code .hg} 에 임시 파일이 없다.</li>
 * <li>parallel(1g): 384 MiB 한 파일 저장소를 빈 저장소 넷으로 동시에 pull 한다.</li>
 * </ul>
 * 나머지 줄은 기존 시험이 맡는다: big-history 의 조상 질의는 {@code S08R113S11M6ScaleHeavyTest}, many-files 의 파일 10만 커밋과 열린 파일 수는
 * {@code CommitManyFilesHeavyTest}, 병합은 {@code MergeManyFilesHeavyTest}, big-verify 는 {@code VerifyBench} 측정이다.
 */
@Tag("heavy")
class S16BigScenesHeavyTest {
    private static String run(Path work, String heap, long minutes, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx" + heap,
                "-XX:+ExitOnOutOfMemoryError", "-XX:-UsePerfData", "-Djava.io.tmpdir=" + work, "-cp", System.getProperty("java.class.path"),
                S16SceneBench.class.getName()));
        cmd.addAll(List.of(args));
        Path out = Files.createTempFile(work, "scene", ".txt");
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(out.toFile()).start();
        boolean done = p.waitFor(minutes, TimeUnit.MINUTES);
        if (!done) {
            p.destroyForcibly();
        }
        String text = Files.readString(out);
        assertThat(done).as(text).isTrue();
        assertThat(p.exitValue()).as(text).isZero();
        return text.lines().filter(l -> l.startsWith("RESULT ")).findFirst().orElseThrow(() -> new AssertionError(text));
    }

    private static String field(String line, String key) {
        for (String t : line.split(" ")) {
            if (t.startsWith(key + "=")) {
                return t.substring(key.length() + 1);
            }
        }
        throw new AssertionError(key + " in " + line);
    }

    @Test
    void bigMergeGraphMergeSquashGraftFinishInTheTableHeapWithNoLeftoverTemporaryFiles() throws Exception {
        Path work = SafeFiles.newTempDir("s16mg");
        try {
            Path repo = work.resolve("mg");
            String built = run(work, "512m", 20, "mgbuild", repo.toString(), "100");
            String ops = run(work, "512m", 10, "mgops", repo.toString(), field(built, "tip"), field(built, "other"), field(built, "old"));
            assertThat(ops).contains("mergeMs=", "squashMs=", "graftMs=");
            try (Stream<Path> s = Files.walk(repo.resolve(".hg"))) {
                assertThat(s.map(p -> p.getFileName().toString()).filter(n -> n.startsWith("journal") || n.endsWith(".tmp") || n.startsWith("recv-")
                        || n.startsWith("stream-fncache-") || n.startsWith("undo.backup.")).toList()).as("남은 임시 파일").isEmpty();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void parallelFourPullsOfTheBigFileRepositoryFinishInOneGigabyte() throws Exception {
        Path work = SafeFiles.newTempDir("s16par");
        try {
            Path src = work.resolve("src");
            run(work, "256m", 10, "bigfile", src.toString(), "384");
            Path dsts = Files.createDirectories(work.resolve("dsts"));
            String r = run(work, "1g", 20, "par", src.toString(), dsts.toString(), "4");
            assertThat(field(r, "newNodesTotal")).isEqualTo("8");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
