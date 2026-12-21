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
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.HgCursor;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.internal.TestHg;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Long-lived handles. Contract: an opened handle reads consistently with the files at a single point in time, and reopening shows outside changes.
 * With outside hg commits, amend (markers), obsstore replacement, bookmarks and phases (from the original when shared) in between, queries on a retained handle
 * must answer as of one point in time (never a mixture), and writes through that handle must not erase outside changes.
 */
class LongLivedHandleRereadTest {
    private static void hg(Path repo, String... args) throws Exception {
        List<String> a = new ArrayList<>(List.of("-R", repo.toString(), "--config", "experimental.evolution=all", "--config",
                "extensions.share="));
        a.addAll(List.of(args));
        TestHg.Out o = TestHg.run(repo, a.toArray(String[]::new));
        assertThat(o.rc()).as(o.out()).isZero();
    }

    private static List<String> seen(Hg hg) throws Exception {
        List<String> out = new ArrayList<>();
        try (HgCursor<io.github.search5.hg4j.model.Changeset> c = hg.log().setStart(hg.tip().call()).call()) {
            for (var cs : c) {
                out.add(cs.node().toString() + " " + cs.phase() + " " + cs.obsolete());
            }
        }
        for (var b : hg.bookmarks().call()) {
            out.add(b.toString());
        }
        return out;
    }

    private static List<String> now(Path repo) throws Exception {
        try (Hg fresh = Hg.open(repo)) {
            return seen(fresh);
        }
    }

    private static String hgView(Path repo) throws Exception {
        TestHg.Out o = TestHg.run(repo, "-R", repo.toString(), "--config", "experimental.evolution=all", "--config",
                "extensions.share=", "log", "-T", "{node} {phase} {bookmarks}\n");
        assertThat(o.rc()).as(o.out()).isZero();
        return o.out();
    }

    private void scenario(boolean share) throws Exception {
        assumeThat(TestHg.available()).isTrue();
        Path dir = SafeFiles.newTempDir("llh");
        try {
            Path src = dir.resolve("src");
            assertThat(TestHg.run(dir, "init", src.toString()).rc()).isZero();
            Files.writeString(src.resolve("a"), "1\n");
            hg(src, "ci", "-qAm", "one");
            Path read = src;
            if (share) {
                read = dir.resolve("shared");
                hg(src, "share", "-U", src.toString(), read.toString());
            }
            List<List<String>> states = new ArrayList<>();
            try (Hg kept = Hg.open(read); Hg tipOnly = Hg.open(read)) {
                states.add(now(read));
                assertThat(seen(kept)).isEqualTo(states.get(0));
                tipOnly.tip().call();
                List<String[]> steps = List.of(new String[] {"ci", "-qm", "two"}, new String[] {"ci", "-q", "--amend", "-m", "two!"},
                        // deleting one marker replaces the obsstore with a new file, so a hidden changeset becomes visible again
                        new String[] {"debugobsolete", "--delete", "0"}, new String[] {"bookmark", "-r", "0", "m"},
                        new String[] {"phase", "-p", "-r", "0"});
                int i = 2;
                for (String[] step : steps) {
                    Files.writeString(src.resolve("a"), i++ + "\n");
                    hg(src, step);
                    states.add(now(read));
                    assertThat(seen(kept)).as(String.join(" ", step)).isIn(states);
                    assertThat(seen(tipOnly)).as("tip 만 읽은 핸들: " + String.join(" ", step)).isIn(states);
                }
                // a write through a stale handle: changesets, bookmarks and phases created outside must survive
                String before = hgView(read);
                kept.bookmark().setName("mine").setTarget(kept.tip().call()).call();
                tipOnly.commit().setParent(new io.github.search5.hg4j.write.ParentSpec.Node(tipOnly.tip().call()))
                        .setUser(new io.github.search5.hg4j.HgUser("t <t@example.org>")).setMessage("kept")
                        .addChange(new io.github.search5.hg4j.write.FileChange.Put("kept",
                                io.github.search5.hg4j.FileContent.of(new byte[] {1}), null)).call();
                String after = hgView(read);
                assertThat(TestHg.run(read, "-R", read.toString(), "--config", "extensions.share=", "verify", "-q").rc()).isZero();
                for (String line : before.split("\n")) {
                    String[] f = line.split(" ", 3);
                    assertThat(after).contains(f[0] + " " + f[1]);
                    if (f.length > 2 && !f[2].isBlank()) {
                        assertThat(after).contains(f[2].strip());
                    }
                }
                assertThat(after).contains("mine");
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void aKeptHandleStaysConsistentAndDoesNotUndoOutsideChanges() throws Exception {
        scenario(false);
    }

    @Test
    void aKeptHandleOnAShareStaysConsistentWithChangesToTheSource() throws Exception {
        scenario(true);
    }
}
