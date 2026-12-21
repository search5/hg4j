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
package io.github.search5.hg4j.internal.push;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.internal.push.S07Replay.Got;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.Json;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * Replays the six S07 {@code parallel} scenes with two real processes (two JVMs) overlapping. The first request parks
 * inside a hook (gated by {@code .hg/gate}) while the second JVM writes to the same repository. Judging is the same as for the
 * two-thread replay inside one JVM (S07VectorTest). Needs a real hg executable ({@code S07Replay.HG}).
 */
@Tag("serial") // relies on cross-process lock contention and timing, so it must not overlap other tests
@Order(5)
class S07TwoProcessTest {
    private static Process start(Path repo, String scene, int step, Path out, Path log) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx256m",
                "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-XX:-UsePerfData", "-Dfile.encoding=UTF-8", "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"), "-cp",
                System.getProperty("java.class.path"), S07StepMain.class.getName(), repo.toString(), scene, String.valueOf(step),
                out.toString()));
        return new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(log.toFile()).start();
    }

    private static Got read(Path out) throws Exception {
        byte[] all = Files.readAllBytes(out);
        int nl = 0;
        while (all[nl] != '\n') {
            nl++;
        }
        return new Got(new String(all, 0, nl, StandardCharsets.UTF_8), Arrays.copyOfRange(all, nl + 1, all.length), false);
    }

    @Test
    void parallelScenesWithTwoRealProcessesMatchTheVectors() throws Exception {
        assumeTrue(Files.isExecutable(Path.of(S07Replay.HG)), "hg 가 없다");
        Map<String, Object> root = Json.map(Vectors.json("S07", "expected.json.xz"));
        RepoBundle repos = Vectors.bundle("S07", "repos.tar.xz");
        List<String> failures = new ArrayList<>();
        int scenes = 0;
        for (Object o : Json.list(root.get("scenarios"))) {
            Map<String, Object> sc = Json.map(o);
            if (sc.get("parallel") == null) {
                continue;
            }
            scenes++;
            String name = Json.str(sc.get("name"));
            Path work = SafeFiles.newTempDir("s07p-");
            Path io = SafeFiles.newTempDir("s07pio-"); // kept apart so that it is not mixed into the state comparison, which counts files created outside the repository
            try {
                Path repo = S07VectorTest.prepare(sc, repos, work);
                Path gate = repo.resolve(".hg/gate");
                Files.createFile(gate);
                List<Object> steps = Json.list(sc.get("steps"));
                Path out0 = io.resolve("out0");
                Path out1 = io.resolve("out1");
                Process a = start(repo, name, 0, out0, io.resolve("log0"));
                for (int i = 0; i < 1200 && !Files.exists(repo.resolve(".hg/gate.inside")) && a.isAlive(); i++) {
                    Thread.sleep(50);
                }
                assertThat(Files.exists(repo.resolve(".hg/gate.inside"))).as(name + ": 첫 프로세스가 훅 안에 들어갔다").isTrue();
                Process b = start(repo, name, 1, out1, io.resolve("log1"));
                boolean doneA = a.waitFor(120, TimeUnit.SECONDS);
                boolean doneB = b.waitFor(120, TimeUnit.SECONDS);
                if (!doneA || !doneB || a.exitValue() != 0 || b.exitValue() != 0) {
                    a.destroyForcibly();
                    b.destroyForcibly();
                    failures.add(name + ": 프로세스 실패 " + (Files.exists(io.resolve("log0")) ? Files.readString(io.resolve("log0")) : "")
                            + (Files.exists(io.resolve("log1")) ? Files.readString(io.resolve("log1")) : ""));
                    continue;
                }
                for (String bad : S07VectorTest.parallelVerdict(Json.map(steps.get(0)), Json.map(steps.get(1)), read(out0), read(out1), repo)) {
                    failures.add(name + " " + bad);
                }
            } finally {
                SafeFiles.deleteTree(work);
                SafeFiles.deleteTree(io);
            }
        }
        assertThat(scenes).isEqualTo(6);
        assertThat(failures).as("실패한 장면").isEmpty();
    }
}
