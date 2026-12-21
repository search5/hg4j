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
package io.github.search5.hg4j.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Real heap exhaustion for the list commands (tags, branches, changesets, status): run in a separate JVM with a small heap, each command either succeeds or
 * ends with a resource error (RESOURCE), and no {@code OutOfMemoryError} reaches the application.
 */
@Tag("heavy")
class ListCommandRealHeapHeavyTest {
    private static final int BRANCHES = 1800;
    private static final int PLAIN = 3000;

    @Test
    void listsEndWithAResultOrAResourceError() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("lrh-");
        try {
            Path repo = work.resolve("r");
            assertThat(TestHg.run(work, "init", "r").rc()).isZero();
            StringBuilder dag = new StringBuilder("+" + PLAIN);
            for (int i = 0; i < BRANCHES; i++) {
                dag.append(" <").append(2).append(" @brwitharatherlongname").append(i).append(" +1");
            }
            assertThat(TestHg.run(repo, "debugbuilddag", dag.toString()).rc()).isZero();
            // a revision with 200,000 files and 200,000 tag lines
            assertThat(TestHg.run(repo, "update", "-q", "-C", "-r", "tip").rc()).isZero();
            String node = TestHg.run(repo, "log", "-r", "0", "-T", "{node}").out().trim();
            StringBuilder tags = new StringBuilder();
            for (int i = 0; i < 200_000; i++) {
                tags.append(node).append(" release-").append(i).append('\n');
            }
            Files.writeString(repo.resolve(".hgtags"), tags);
            Path many = Files.createDirectory(repo.resolve("many"));
            for (int i = 0; i < 40_000; i++) {
                Files.write(many.resolve("a-file-with-a-long-name-" + i), new byte[0]);
            }
            assertThat(TestHg.run(repo, "commit", "-A", "-q", "-m", "big", "-u", "t").rc()).isZero();
            Files.writeString(work.resolve("nodes"), TestHg.run(repo, "log", "-T", "{node}\\n").out());
            List<String> seen = new ArrayList<>();
            for (String what : new String[] {"tags", "branches", "changesets", "status"}) {
                boolean resource = false;
                for (String xmx : new String[] {"8m", "16m", "40m"}) {
                    Path log = work.resolve(what + xmx + ".log");
                    Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx" + xmx,
                            "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"), "-cp", System.getProperty("java.class.path"),
                            ListCommandRealHeapHeavyTest.class.getName(), repo.toString(), what, work.resolve("nodes").toString())
                            .redirectErrorStream(true).redirectOutput(log.toFile()).start();
                    boolean done = p.waitFor(3, TimeUnit.MINUTES);
                    p.destroyForcibly();
                    assertThat(done).isTrue();
                    String out = new String(Files.readAllBytes(log), StandardCharsets.UTF_8);
                    assertThat(p.exitValue()).as(what + " " + xmx + ": " + out).isZero();
                    seen.add(what + " " + xmx + " " + out.strip());
                    resource |= out.contains("RESOURCE");
                }
                assertThat(resource || what.equals("branches")).as(what + " 은 가장 작은 힙에서 모자라야 시험이 된다: " + seen).isTrue();
            }
            System.out.println(seen);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** Separate JVM: the arguments are the repository and the command. Exits 0 on a result or a resource error. */
    public static void main(String[] args) throws Exception {
        String result;
        try (Hg hg = Hg.open(Path.of(args[0]))) {
            result = "OK " + run(hg, args[1], Path.of(args[2]));
        } catch (HgException e) {
            if (e.kind() != HgErrorKind.RESOURCE) {
                throw e;
            }
            result = "RESOURCE";
        }
        System.out.println(result);
        System.exit(0);
    }

    private static int run(Hg hg, String what, Path nodes) throws Exception {
        switch (what) {
            case "tags" -> {
                return hg.tags().call().size();
            }
            case "branches" -> {
                return hg.branches().call().size();
            }
            case "changesets" -> {
                var command = hg.changesets();
                for (String hex : Files.readAllLines(nodes)) {
                    command.addNode(io.github.search5.hg4j.NodeId.fromHex(hex));
                }
                return command.setIncludeRaw(true).call().size();
            }
            default -> {
                int n = 0;
                try (var files = hg.status().setFrom(new io.github.search5.hg4j.RevisionSelector.NullRevision()).setTo(new io.github.search5.hg4j.RevisionSelector.Tip()).call()) {
                    for (var f : files) {
                        assert f != null;
                        n++;
                    }
                }
                return n;
            }
        }
    }
}
