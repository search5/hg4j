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

import io.github.search5.hg4j.HgCursor;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.internal.TestHg;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Read-rule candidate R3b2-26 (S11 H-7b, TR-7 and the cleanup under it): pins in one place the result of giving a string that cannot be a repository path
 * to every query that takes a path input.
 */
class ReadPathShapesAllQueriesTest {
    private static final List<String> SHAPES =
            List.of("", ".", "..", "/d/f", "d//f", "d/../d/f", "./d/f", "d/f/", "d/", "/", "d\0f", "d\nf",
            "d//", "./d", "d/.", "d/./f");

    private static String outcome(Callable<String> query) throws Exception {
        try {
            return query.call();
        } catch (HgLookupException e) {
            return e.kind().name();
        } catch (HgException e) {
            return e.getClass().getSimpleName();
        }
    }

    private static <T> String count(HgCursor<T> cursor) throws Exception {
        try (HgCursor<T> c = cursor) {
            int n = 0;
            for (T ignored : c) {
                n++;
            }
            return Integer.toString(n);
        }
    }

    private static io.github.search5.hg4j.NodeId head(Path repo) throws Exception {
        return io.github.search5.hg4j.NodeId.fromHex(TestHg.run(repo, "log", "-r", "0", "-T", "{node}").out());
    }

    @Test
    void everyPathQueryAnswersTheSameWayForShapesThatAreNoRepositoryPath() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("pathshapes-");
        try {
            Path repo = work.resolve("r");
            assertThat(TestHg.run(work, "init", repo.toString()).rc()).isZero();
            Files.createDirectory(repo.resolve("d"));
            Files.writeString(repo.resolve("d/f"), "1\n");
            assertThat(TestHg.run(repo, "commit", "-A", "-m", "a").rc()).isZero();
            Map<String, String> got = new LinkedHashMap<>();
            try (Hg h = Hg.open(repo)) {
                var tip = new io.github.search5.hg4j.RevisionSelector.Rev(0);
                var start = h.cat().setRevision(tip).setPath("d/f").call().length > 0 ? head(repo) : null;
                for (String p : SHAPES) {
                    List<String> row = new ArrayList<>();
                    row.add("cat=" + outcome(() -> "len" + h.cat().setRevision(tip).setPath(p).call().length));
                    row.add("annotate=" + outcome(() -> {
                        h.annotate().setRevision(tip).setPath(p).call();
                        return "ok";
                    }));
                    row.add("findOne=" + outcome(() -> String.valueOf(h.manifest().setRevision(tip).setPath(p).findOne() != null)));
                    row.add("status=" + outcome(() -> count(h.status().setFrom(new io.github.search5.hg4j.RevisionSelector.NullRevision())
                            .setTo(tip).setPaths(List.of(p)).call())));
                    row.add("tree=" + outcome(() -> count(h.tree().setRevision(tip).setFolder(p).call())));
                    row.add("log=" + outcome(() -> count(h.log().setStart(start).setPath(p).call())));
                    row.add("diff=" + outcome(() -> {
                        var out = new java.io.ByteArrayOutputStream();
                        h.diff().setChangeset(tip).setPaths(List.of(p)).copyTo(out);
                        return out.size() == 0 ? "none" : "some";
                    }));
                    row.add("copy=" + outcome(() -> String.valueOf(h.copySource().setRevision(tip).setPath(p).call() != null)));
                    got.put(p.replace("\0", "\\0").replace("\n", "\\n"), String.join(" ", row));
                }
            }
            String none = "cat=UNKNOWN annotate=UNKNOWN findOne=UNKNOWN status=0 tree=UNKNOWN log=UNKNOWN diff=none copy=UNKNOWN";
            String file = "cat=len2 annotate=ok findOne=true status=1 tree=NOT_A_FOLDER log=1 diff=some copy=false";
            String folder = "cat=NOT_A_FILE annotate=NOT_A_FILE findOne=true status=1 tree=1 log=1 diff=some copy=UNKNOWN";
            Map<String, String> want = new LinkedHashMap<>();
            // empty string: queries about a single file get a missing file (S16 P-5); queries that take a folder (tree, history) get the root (same as hg log "")
            want.put("", "cat=UNKNOWN annotate=UNKNOWN findOne=false status=0 tree=1 log=1 diff=none copy=UNKNOWN");
            for (String p : List.of(".", "..", "/d/f", "d/../d/f", "/", "d\\0f")) {
                want.put(p, none);
            }
            for (String p : List.of("d//f", "./d/f", "d/f/", "d/./f")) {
                want.put(p, file);
            }
            for (String p : List.of("d/", "d//", "./d", "d/.")) {
                want.put(p, folder);
            }
            want.put("d\\nf", "cat=UNKNOWN annotate=UNKNOWN findOne=false status=0 tree=UNKNOWN log=0 diff=none copy=UNKNOWN");
            assertThat(got).containsExactlyInAnyOrderEntriesOf(want);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
