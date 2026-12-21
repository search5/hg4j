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
 * The large-repository scenes of the S16 9.2 table (T9.2-2 to 6). Scenes with 50,000 revisions or 100,000 files take minutes to a quarter of an hour at full size
 * (for example building a history of about 50,000 merged revisions with the same tool, {@link S16SceneBench}, or running a merge), so this test runs
 * reduced sizes under the heap limits of the table and pins the same pass conditions (finishes, no out-of-memory, no temporary files on disk):
 * <ul>
 * <li>big-merge-graph (512m): in a merge history of about 10,000 revisions, merging two heads far apart, squash and graft finish and leave no temporary files in {@code .hg}.</li>
 * <li>parallel (1g): four empty repositories pull a single-file 384 MiB repository at the same time.</li>
 * </ul>
 * The remaining scenes are covered elsewhere: ancestor queries of big-history by {@code S08R113S11M6ScaleHeavyTest}, committing 100,000 files and the open-file count of many-files by
 * {@code CommitManyFilesHeavyTest}, merging by {@code MergeManyFilesHeavyTest}, and big-verify by the {@code VerifyBench} measurement.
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
