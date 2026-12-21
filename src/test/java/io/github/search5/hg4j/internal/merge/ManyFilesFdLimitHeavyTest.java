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
package io.github.search5.hg4j.internal.merge;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.query.ArchiveFormat;
import io.github.search5.hg4j.model.GraftOutcome;
import io.github.search5.hg4j.model.MergeOutcome;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * In a JVM with an open-file limit of 256, repeats commit, merge, graft, squash, bundle, unbundle, pull, archive and verify with
 * 2000 files in one process. If the number of handles grows with the file count or leaks, the run fails with {@code Too many open files}.
 */
@Tag("heavy")
class ManyFilesFdLimitHeavyTest {
    @TempDir
    Path tmp;

    @Test
    void manyFilesUnderASmallDescriptorLimit() throws Exception {
        Path log = tmp.resolve("log");
        Process p = new ProcessBuilder("bash", "-c", "ulimit -n 256; test \"$(ulimit -n)\" = 256 && exec \"$@\"", "x",
                Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx256m", "-XX:-MaxFDLimit", "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"), "-cp",
                System.getProperty("java.class.path"), Probe.class.getName(), tmp.toString())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        boolean done = p.waitFor(10, TimeUnit.MINUTES);
        if (!done) {
            p.destroyForcibly();
        }
        String out = Files.readString(log);
        assertThat(done && p.exitValue() == 0).as(out).isTrue();
        assertThat(out).contains("DONE").doesNotContain("Too many open files");
    }

    /** The executable that runs under the limit. */
    public static final class Probe {
        private static final int FILES = 2000;
        private static final HgUser USER = new HgUser("t <t@e>");
        private static final OffsetDateTime WHEN = OffsetDateTime.parse("2026-01-02T03:04:05Z");

        private Probe() {}

        private static NodeId commit(Hg hg, ParentSpec parent, int editedLine, String mark) throws Exception {
            var c = hg.commit().setParent(parent).setUser(USER).setMessage(mark).setDate(WHEN);
            for (int i = 0; i < FILES; i++) {
                StringBuilder s = new StringBuilder();
                for (int line = 0; line < 12; line++) {
                    s.append(line == editedLine ? mark : "line" + line).append(' ').append(i).append('\n');
                }
                c.addChange(new FileChange.Put("d" + i % 40 + "/f" + i, FileContent.of(s.toString().getBytes(StandardCharsets.UTF_8)), null));
            }
            return c.call().node();
        }

        private static OpenOptions options() {
            return OpenOptions.defaults().environment(HgEnvironment.builder()
                    .addressPolicy(AddressPolicy.builder().allowLocalSources(true).build()).build());
        }

        public static void main(String[] args) throws Exception {
            Path dir = Path.of(args[0]);
            Path repo = dir.resolve("r");
            Hg.init().setDirectory(repo).call();
            try (Hg hg = Hg.open(repo, options())) {
                NodeId base = commit(hg, new ParentSpec.Root(), -1, "base");
                NodeId ours = commit(hg, new ParentSpec.Node(base), 1, "ours");
                NodeId theirs = commit(hg, new ParentSpec.Node(base), 9, "theirs");
                for (int round = 0; round < 3; round++) {
                    var merge = hg.merge().setP1(ours).setP2(theirs).setUser(USER).setMessage("m" + round).setDate(WHEN).call();
                    require(merge instanceof MergeOutcome.Created, merge);
                    var squash = hg.squash().setP1(ours).setP2(theirs).setUser(USER).setMessage("s" + round).setDate(WHEN).call();
                    require(squash instanceof MergeOutcome.Created, squash);
                    var graft = hg.graft().setDestination(ours).setSources(List.of(theirs)).setUser(USER)
                            .setDate(WHEN.plusSeconds(round)).call();
                    require(graft instanceof GraftOutcome.Applied, graft);
                    hg.archive().setRevision(theirs).setFormat(ArchiveFormat.TGZ).setOutput(OutputStream.nullOutputStream()).call();
                    System.out.println("round " + round);
                }
                require(hg.verify().call().ok(), "verify");
                Path bundle = dir.resolve("all.hg");
                hg.bundle().setAll(true).setOutput(bundle).call();
                for (String kind : List.of("pull", "unbundle")) {
                    Path copy = dir.resolve(kind);
                    Hg.init().setDirectory(copy).call();
                    try (Hg other = Hg.open(copy, options())) {
                        if (kind.equals("pull")) {
                            other.pull().setSource(repo.toString()).call();
                        } else {
                            other.unbundle().setSource(bundle).call();
                        }
                        require(other.verify().call().ok(), kind);
                    }
                }
            }
            System.out.println("DONE");
        }

        private static void require(boolean ok, Object what) {
            if (!ok) {
                throw new IllegalStateException(String.valueOf(what));
            }
        }
    }
}
