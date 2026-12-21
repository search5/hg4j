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

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.transport.BundleSpec;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Integration test of a stream write running concurrently with a real commit transaction (S04 E-61a and B-16, V08). A file splits from
 * an inline index into a separate data file (a revision over 128 KiB) and {@code rollback} happens while the stream is in flight. The
 * finished stream must contain either the content as of when its file list was fixed or fail cleanly, and no outcome may break real hg
 * {@code verify}.
 */
@Tag("serial")
class StreamConcurrentWriteTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    @Test
    void streamWhileCommitsSplitInlineRevlogAndRollbackStaysConsistent() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("s04-conc");
        try (Hg writer = Hg.init().setDirectory(work.resolve("r")).setOptions(options()).call()) {
            writer.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("base").setDate(WHEN).setAllowEmpty(true)
                    .call();
            Path repo = work.resolve("r");
            AtomicBoolean done = new AtomicBoolean();
            List<Throwable> writerErrors = new ArrayList<>();
            Thread t = new Thread(() -> {
                try {
                    Random rnd = new Random(7);
                    StringBuilder text = new StringBuilder();
                    NodeId parent = writer.tip().call();
                    for (int i = 0; i < 90; i++) {
                        for (int k = 0; k < 1500; k++) {
                            text.append(Long.toHexString(rnd.nextLong())).append(' ').append(i).append('\n');
                        }
                        var r = writer.commit().setParent(new ParentSpec.Node(parent)).setUser(USER).setMessage("c" + i)
                                .setDate(WHEN).addChange(new FileChange.Put("big.txt",
                                        FileContent.of(text.toString().getBytes(StandardCharsets.UTF_8)), null))
                                .call();
                        parent = r.node();
                        if (i % 9 == 8) {
                            assertThat(writer.rollback().call().applied()).isTrue();
                            parent = writer.tip().call();
                        }
                    }
                } catch (Throwable e) {
                    writerErrors.add(e);
                } finally {
                    done.set(true);
                }
            });
            t.start();
            int ok = 0;
            int cleanFailures = 0;
            int round = 0;
            List<String> bad = new ArrayList<>();
            while (!done.get() || round < 3) {
                round++;
                Path bundle = work.resolve("s" + round + ".hg");
                Path dst = work.resolve("d" + round);
                try (Hg reader = Hg.open(repo, options())) {
                    reader.bundle().setOutput(bundle).setSpec(BundleSpec.parse("none-streamv2")).setAll(true).call();
                } catch (Exception e) {
                    cleanFailures++;
                    Files.deleteIfExists(bundle);
                    continue;
                }
                assertThat(TestHg.run(work, "init", dst.toString()).rc()).isZero();
                TestHg.Out u = TestHg.run(work, "-R", dst.toString(), "unbundle", bundle.toString());
                TestHg.Out v = TestHg.run(work, "-R", dst.toString(), "verify", "-q");
                if (u.rc() != 0 || v.rc() != 0) {
                    bad.add("round " + round + " unbundle rc=" + u.rc() + " " + u.out() + " verify rc=" + v.rc() + " " + v.out());
                } else {
                    ok++;
                }
            }
            t.join();
            System.out.println("S04 동시 stream: 성공 " + ok + ", 깨끗한 실패 " + cleanFailures + ", 라운드 " + round);
            assertThat(writerErrors).isEmpty();
            assertThat(bad).isEmpty();
            assertThat(ok).as("흐름이 한 번도 성공하지 못함").isPositive();
            // The repository is intact after it finishes
            TestHg.Out v = TestHg.run(work, "-R", repo.toString(), "verify", "-q");
            assertThat(v.rc()).as(v.out()).isZero();
            assertThat(Files.list(repo.resolve(".hg/store")).filter(p -> p.getFileName().toString().startsWith("hg4j-stream"))
                    .count()).as("스냅샷 폴더가 남지 않는다").isZero();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
