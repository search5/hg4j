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

import io.github.search5.hg4j.internal.store.RepoLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S02 reference: the results of recovering 449 interrupted states with recover (5.4, the section 10 bundled recover). */
class RecoverVectorTest {
    @Test
    void recoverAllCrashStates() throws Exception {
        String stale = StateRepos.staleOwner();
        int n = 0;
        int rolled = 0;
        List<String> bad = new ArrayList<>();
        for (Map<String, Object> r : StateRepos.records()) {
            if (!"crash".equals(r.get("k"))) {
                continue;
            }
            n++;
            String name = (String) r.get("name");
            Path d = StateRepos.make(StateRepos.map(r.get("state")), stale);
            try {
                boolean journal = (Boolean) r.get("journal");
                Recovery.Outcome out = Recovery.recover(RepoLayout.open(d), 0);
                if (out != (journal ? Recovery.Outcome.ROLLED : Recovery.Outcome.NONE)) {
                    bad.add(name + " answer " + out);
                    continue;
                }
                if (journal) {
                    rolled++;
                }
                Map<String, String> got = StateRepos.contents(d);
                got.remove("bookmarks.rollback.bak"); // S02 A-92: the preserved copy from before deletion is intentionally left one more than hg does
                Map<String, String> want = StateRepos.stateContents(StateRepos.map(r.get("recovered")));
                if (!got.equals(want)) {
                    bad.add(name + " files " + StateRepos.diff(got, want));
                }
                for (String left : new String[] {"wlock", "store/lock", "store/journal", "store/journal.backupfiles"}) {
                    if (journal && Files.exists(d.resolve(".hg").resolve(left), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                        bad.add(name + " leftover " + left);
                    }
                }
                List<String> nodes = StateRepos.changelogNodes(d);
                List<Object> view = StateRepos.list(r.get("recovered_view"));
                List<String> want2 = new ArrayList<>();
                for (Object v : view) {
                    want2.add((String) StateRepos.list(v).get(0));
                }
                if (nodes != null && !nodes.equals(want2)) {
                    bad.add(name + " view");
                }
                if (Recovery.recover(RepoLayout.open(d), 0) != Recovery.Outcome.NONE) {
                    bad.add(name + " again");
                }
            } catch (RuntimeException | java.io.IOException e) {
                bad.add(name + " " + e);
            } finally {
                SafeFiles.deleteTree(d);
            }
        }
        assertThat(n).isEqualTo(449);
        assertThat(rolled).as("journal 이 있는 상태").isLessThanOrEqualTo(359);
        assertThat(bad).as("실패 %d/%d", bad.size(), n).isEmpty();
    }
}
