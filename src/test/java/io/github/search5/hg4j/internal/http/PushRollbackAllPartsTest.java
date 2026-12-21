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
package io.github.search5.hg4j.internal.http;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * 10002 (S02 A-72, A-73): even when a single HTTP push request from a real hg changes changesets, bookmarks and phases together (the server rejects obsolescence markers even from a client that has them), one rollback (by the library and by
 * a real {@code hg rollback -f}) restores the files to their state before the push.
 */
class PushRollbackAllPartsTest {
    private static final List<String> EVOLVE = List.of("--config", "experimental.evolution=all");

    private static void ok(ContainerFx fx, Path cwd, String... args) throws Exception {
        S06Scenes.Run r = ContainerFx.hg(S06Scenes.HG, fx.dir, cwd, args);
        assertThat(r.code()).as(String.join(" ", args) + "\n" + r.out() + r.err()).isZero();
    }

    private static Map<String, String> state(Path repo) throws Exception {
        Map<String, String> m = new TreeMap<>();
        Path hg = repo.resolve(".hg");
        try (Stream<Path> s = Files.walk(hg)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                String rel = hg.relativize(p).toString();
                if (!Files.isRegularFile(p) || rel.startsWith("cache") || rel.startsWith("wcache") || rel.contains("undo")
                        || rel.contains("journal") || rel.endsWith(".nd") || rel.endsWith(".n") || rel.equals("last-message.txt")
                        || rel.endsWith(".rollback.bak") || Files.size(p) == 0) {
                    continue;
                }
                m.put(rel, new String(Files.readAllBytes(p), StandardCharsets.ISO_8859_1));
            }
        }
        return m;
    }

    private static void copy(Path from, Path to) throws Exception {
        assertThat(new ProcessBuilder("cp", "-a", from.toString(), to.toString()).inheritIO().start().waitFor()).isZero();
    }

    @Test
    void oneRollbackUndoesAPushThatChangedSeveralThings() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        // server configuration is read at open time, so create the repository first and open it afterwards
        Path work = vectors.SafeFiles.newTempDir("pushrollback-");
        Path repo = work.resolve("r");
        ContainerFx.run(S06Scenes.hg(S06Scenes.HG, work, work,
                List.of("init", repo.toString(), "--config", "format.use-persistent-nodemap=false"), 120), "init");
        Files.writeString(repo.resolve(".hg/hgrc"), ServerFixture.BASE_RC + "[experimental]\nevolution=all\n[phases]\npublish=false\n",
                StandardOpenOption.APPEND, StandardOpenOption.CREATE);
        try (ContainerFx fx = ContainerFx.open(new TomcatContainerTest().maker(), repo, null, 0,
                io.github.search5.hg4j.server.LfsServing.FOLLOW_CONFIG)) {
            Path c = fx.dir.resolve("client");
            String r = c.toString();
            ok(fx, fx.dir, "init", r);
            Files.writeString(c.resolve("f"), "one\n");
            ok(fx, c, "-R", r, "commit", "-qAm", "one", "-d", "0 0");
            Files.writeString(c.resolve("f"), "two\n");
            ok(fx, c, "-R", r, "commit", "-qm", "two", "-d", "1 0");
            ok(fx, c, "-R", r, "bookmark", "bm");
            ok(fx, c, "-R", r, "push", "-B", "bm", fx.url("alice"));
            Map<String, String> before = state(fx.repo);

            // a new changeset (an amend that creates an obsolescence marker), promotion of the changeset below it to public, and a bookmark move
            Files.writeString(c.resolve("f"), "two amended\n");
            ok(fx, c, "-R", r, EVOLVE.get(0), EVOLVE.get(1), "commit", "-q", "--amend", "-m", "two amended", "-d", "2 0");
            ok(fx, c, "-R", r, "phase", "--public", "-r", "0");
            ok(fx, c, "-R", r, EVOLVE.get(0), EVOLVE.get(1), "push", "-B", "bm", fx.url("alice"));
            Map<String, String> after = state(fx.repo);
            for (String part : List.of("store/00changelog.i", "store/phaseroots", "bookmarks")) {
                String key = part.equals("bookmarks") && !after.containsKey(part) ? "store/bookmarks" : part;
                assertThat(after.get(key)).as("push 가 바꾼 것: " + key).isNotNull().isNotEqualTo(before.get(key));
            }

            // the server does not accept the obsolescence marker (S07 R-52)
            assertThat(after).doesNotContainKey("store/obsstore");

            Path byHg = fx.dir.resolve("byhg");
            copy(fx.repo, byHg);
            S06Scenes.Run back = S06Scenes.hg(S06Scenes.HG, fx.dir, null,
                    List.of("-R", byHg.toString(), "--config", "ui.rollback=true", "rollback", "-f"), 300);
            assertThat(back.code()).as(back.out() + back.err()).isZero();
            assertThat(state(byHg)).as("실제 hg rollback").isEqualTo(before);

            try (Hg hg = Hg.open(fx.repo)) {
                assertThat(hg.rollback().call().applied()).isTrue();
            }
            assertThat(state(fx.repo)).as("라이브러리 rollback").isEqualTo(before);
        }
    }
}
