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
package io.github.search5.hg4j.internal.txn;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.store.RepoLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S02 reference: 6 rollback cases (dry run, running again reports nothing, hard-link duplicate unchanged) and the state with a leftover journal (rollback-abandoned). */
class RollbackVectorTest {
    private static Map<String, Map<String, Object>> scenarios() throws Exception {
        Map<String, Map<String, Object>> m = new java.util.HashMap<>();
        for (Map<String, Object> r : StateRepos.records()) {
            if ("scenario".equals(r.get("k"))) {
                m.put((String) r.get("name"), r);
            }
        }
        return m;
    }

    @Test
    void rollbackScenarios() throws Exception {
        Map<String, Map<String, Object>> sc = scenarios();
        List<String> bad = new ArrayList<>();
        int n = 0;
        for (Map<String, Object> r : StateRepos.records()) {
            if (!"rollback".equals(r.get("k"))) {
                continue;
            }
            n++;
            String name = (String) r.get("name");
            String[] words = ((String) StateRepos.list(r.get("first")).get(1)).split(" ");
            int rev = Integer.parseInt(words[6]);
            String op = ((String) StateRepos.list(r.get("first")).get(1)).split("\\(undo ")[1].split("\\)")[0];
            Path d = StateRepos.make(StateRepos.map(sc.get(name).get("after")), StateRepos.staleOwner());
            try {
                Map<String, String> before = StateRepos.contents(d);
                Rollback.Result dry = Rollback.rollback(RepoLayout.open(d), 0, true);
                if (!dry.applied() || dry.tipAfter() != rev || !dry.transactionName().equals(op)
                        || !StateRepos.contents(d).equals(before)) {
                    bad.add(name + " dry " + dry);
                }
                Rollback.Result res = Rollback.rollback(RepoLayout.open(d), 0, false);
                if (!res.applied() || res.tipAfter() != rev || !res.transactionName().equals(op)) {
                    bad.add(name + " answer " + res);
                }
                Map<String, String> got = StateRepos.contents(d);
                got.remove("bookmarks.rollback.bak"); // S02 A-92: the preserved copy from before deletion is intentionally left one more than hg does
                Map<String, String> want = StateRepos.stateContents(StateRepos.map(r.get("result")));
                if (!got.equals(want)) {
                    bad.add(name + " files " + StateRepos.diff(got, want));
                }
                if (Rollback.rollback(RepoLayout.open(d), 0, false).applied()) {
                    bad.add(name + " twice");
                }
                if (Files.exists(d.resolve(".hg/wlock"), java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        || Files.exists(d.resolve(".hg/store/lock"), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    bad.add(name + " lock left");
                }
            } finally {
                SafeFiles.deleteTree(d);
            }
        }
        assertThat(n).isEqualTo(6);
        assertThat(bad).isEmpty();
    }

    @Test
    void rollbackLeavesHardLinkTwinUntouched() throws Exception {
        Map<String, Map<String, Object>> sc = scenarios();
        List<String> bad = new ArrayList<>();
        for (String name : new String[] {"pull", "pull-hooks", "pull-empty", "phase", "bookmark", "bookmark-first"}) {
            Path d = StateRepos.make(StateRepos.map(sc.get(name).get("after")), StateRepos.staleOwner());
            Path twin = SafeFiles.newTempDir("twin");
            try {
                SafeFiles.deleteTree(twin);
                copyWithLinks(d, twin);
                Map<String, byte[]> keep = new java.util.TreeMap<>();
                for (String f : StateRepos.files(twin)) {
                    if (!Files.isSymbolicLink(twin.resolve(".hg").resolve(f))) {
                        keep.put(f, Files.readAllBytes(twin.resolve(".hg").resolve(f)));
                    }
                }
                Rollback.rollback(RepoLayout.open(d), 0, false);
                for (Map.Entry<String, byte[]> e : keep.entrySet()) {
                    if (!java.util.Arrays.equals(e.getValue(), Files.readAllBytes(twin.resolve(".hg").resolve(e.getKey())))) {
                        bad.add(name + " " + e.getKey());
                    }
                }
            } finally {
                SafeFiles.deleteTree(d);
                SafeFiles.deleteTree(twin);
            }
        }
        assertThat(bad).isEmpty();
    }

    private static void copyWithLinks(Path from, Path to) throws java.io.IOException {
        try (var s = Files.walk(from)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                Path t = to.resolve(from.relativize(p).toString());
                if (Files.isSymbolicLink(p)) {
                    Files.createSymbolicLink(t, Files.readSymbolicLink(p));
                } else if (Files.isDirectory(p)) {
                    Files.createDirectories(t);
                } else {
                    Files.createLink(t, p);
                }
            }
        }
    }

    @Test
    void rollbackRefusedWhenAbandonedJournalExists() throws Exception {
        String stale = StateRepos.staleOwner();
        int n = 0;
        List<String> bad = new ArrayList<>();
        for (Map<String, Object> r : StateRepos.records()) {
            if (!"crash".equals(r.get("k")) || !(Boolean) r.get("journal")
                    || !StateRepos.map(r.get("state")).containsKey("store/undo")) {
                continue;
            }
            n++;
            Path d = StateRepos.make(StateRepos.map(r.get("state")), stale);
            try {
                Map<String, String> before = StateRepos.contents(d);
                try {
                    Rollback.rollback(RepoLayout.open(d), 0, false);
                    bad.add(r.get("name") + " not refused");
                } catch (TxnException e) {
                    if (e.kind() != HgErrorKind.ABANDONED) {
                        bad.add(r.get("name") + " kind " + e.kind());
                    }
                }
                if (!StateRepos.contents(d).equals(before)) {
                    bad.add(r.get("name") + " changed");
                }
            } finally {
                SafeFiles.deleteTree(d);
            }
        }
        assertThat(n).isGreaterThan(0);
        assertThat(bad).isEmpty();
    }
}
