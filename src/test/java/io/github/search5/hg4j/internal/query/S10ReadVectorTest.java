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
package io.github.search5.hg4j.internal.query;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/** S10 reference vectors {@code read.json.xz} (422 cases): effective phases, visible revisions (visible, served), bookmarks and marker interpretation. */
class S10ReadVectorTest {
    private static final HexFormat HEX = HexFormat.of();

    private record Outcome(int total, List<String> failures) {}

    private static List<?> rows() throws Exception {
        return (List<?>) Vectors.json("S10", "read.json.xz");
    }

    private static Path prepare(RepoBundle bundle, Map<?, ?> row) throws Exception {
        Path root = bundle.freshCopy((String) row.get("repo"));
        Path repo = root.resolve((String) row.get("repo"));
        for (Map.Entry<?, ?> f : ((Map<?, ?>) row.get("files")).entrySet()) {
            Path target = repo.resolve(".hg").resolve((String) f.getKey());
            Files.createDirectories(target.getParent());
            Files.write(target, HEX.parseHex((String) f.getValue()));
        }
        return repo;
    }

    private static List<Integer> ints(Object o) {
        List<Integer> out = new ArrayList<>();
        for (Object v : (List<?>) o) {
            out.add(((Number) v).intValue());
        }
        return out;
    }

    private interface Check {
        String run(RepoState st, Map<?, ?> expect, Map<?, ?> row) throws Exception;
    }

    private Outcome run(Check check) throws Exception {
        RepoBundle bundle = Vectors.bundle("S10", "repos.tar.xz");
        List<String> failures = new ArrayList<>();
        int total = 0;
        for (Object o : rows()) {
            Map<?, ?> row = (Map<?, ?>) o;
            Path repo = prepare(bundle, row);
            total++;
            String bad;
            try {
                OpenRepo open = OpenRepo.open(repo, HgEnvironment.builder().build());
                bad = check.run(RepoState.of(open), (Map<?, ?>) row.get("expect"), row);
            } catch (Throwable t) {
                bad = t.toString();
            } finally {
                SafeFiles.deleteTree(repo.getParent());
            }
            if (bad != null) {
                failures.add(row.get("id") + " " + bad);
            }
        }
        return new Outcome(total, failures);
    }

    private static void assertNoFailures(Outcome o) {
        assertThat(o.total()).isGreaterThan(400);
        assertThat(o.failures()).as("failed %d of %d, first: %s", o.failures().size(), o.total(),
                o.failures().stream().limit(3).toList()).isEmpty();
    }

    @Test
    void effectivePhases() throws Exception {
        assertNoFailures(run((st, e, row) -> {
            List<Integer> got = new ArrayList<>();
            for (byte b : st.phases()) {
                got.add((int) b);
            }
            return got.equals(ints(e.get("phases"))) ? null : "got " + got + " want " + e.get("phases");
        }));
    }

    @Test
    void visibleViews() throws Exception {
        assertNoFailures(run((st, e, row) -> {
            List<Integer> visible = new ArrayList<>();
            for (int r : st.visibleRevs(io.github.search5.hg4j.HgScope.INCLUDING_SECRET)) {
                visible.add(r);
            }
            List<Integer> served = new ArrayList<>();
            for (int r : st.visibleRevs(io.github.search5.hg4j.HgScope.VISIBLE)) {
                served.add(r);
            }
            if (!visible.equals(ints(e.get("view_visible")))) {
                return "visible got " + visible + " want " + e.get("view_visible");
            }
            return served.equals(ints(e.get("view_served"))) ? null : "served got " + served + " want " + e.get("view_served");
        }));
    }

    @Test
    void immutableViewIsTheServedViewWithoutDraft() throws Exception {
        // The vector's view_immutable is the served set minus drafts (the definition of the not yet supported server.view=immutable: S10 6.2),
        // and view_served.hidden is the served set computed without the hidden calculation (phases 0 and 1). The server never uses
        // immutable and always uses served
        assertNoFailures(run((st, e, row) -> {
            List<Integer> immutable = new ArrayList<>();
            for (int r : st.visibleRevs(io.github.search5.hg4j.HgScope.VISIBLE)) {
                if (st.phases()[r] == 0) {
                    immutable.add(r);
                }
            }
            List<Integer> servedNoHidden = new ArrayList<>();
            for (int r = 0; r < st.phases().length; r++) {
                if (st.phases()[r] == 0 || st.phases()[r] == 1) {
                    servedNoHidden.add(r);
                }
            }
            if (!immutable.equals(ints(e.get("view_immutable")))) {
                return "immutable got " + immutable + " want " + e.get("view_immutable");
            }
            return servedNoHidden.equals(ints(e.get("view_served.hidden"))) ? null
                    : "served.hidden got " + servedNoHidden + " want " + e.get("view_served.hidden");
        }));
    }

    @Test
    void bookmarksParsedAndSortedByName() throws Exception {
        assertNoFailures(run((st, e, row) -> {
            List<String> got = new ArrayList<>();
            for (Bookmarks.Entry b : st.bookmarks()) {
                got.add(HEX.formatHex(b.name()) + ":" + HEX.formatHex(b.node()));
            }
            List<String> want = new ArrayList<>();
            for (Object o : (List<?>) e.get("bookmarks")) {
                List<?> p = (List<?>) o;
                want.add(p.get(0) + ":" + p.get(1));
            }
            return got.equals(want) ? null : "got " + got + " want " + want;
        }));
    }

    @Test
    void markersDescribed() throws Exception {
        assertNoFailures(run((st, e, row) -> {
            List<String> got = st.markers().stream().map(ObsMarker::describe).toList();
            return got.equals(e.get("markers")) ? null : "got " + got + " want " + e.get("markers");
        }));
    }
}
