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
package io.github.search5.hg4j.internal.write;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.txn.Transaction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Base eviction: even after the text of a revision added in the same transaction is evicted from the in-memory cache, deltas are still built against that
 * revision (the evicted text is rebuilt from the file written so far). A delta against the parent must come out regardless of the cache size.
 */
class EvictedBaseDeltaTest {
    private static String lines(Random r, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            sb.append("line x %016x%016x\n".formatted(r.nextLong(), r.nextLong()));
        }
        return sb.toString();
    }

    private static Path newRepo(Path work) throws Exception {
        TestHg.Out o = TestHg.run(work, "init", "r");
        assumeTrue(o.rc() == 0);
        return work.resolve("r");
    }

    @Test
    void 밀려난_부모를_바탕으로도_delta_를_만든다() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("evict");
        try {
            Path repo = newRepo(work);
            RepoLayout layout = RepoLayout.open(repo);
            Random rnd = new Random(5);
            String r0 = lines(rnd, 2000);
            int revs = 400;
            List<byte[]> texts = new ArrayList<>();
            try (Transaction tx = Transaction.open(layout, "commit", List.of(), 0)) {
                StoreWriter sw = new StoreWriter(tx);
                for (int i = 0; i < revs; i++) {
                    String t;
                    int p1;
                    if (i == 0) {
                        t = r0;
                        p1 = -1;
                    } else if (i % 2 == 1) {
                        t = lines(rnd, 2000); // a completely different text: the immediately preceding revision is useless as a base
                        p1 = 0;
                    } else {
                        t = r0.replaceFirst("line x", "line y"); // differs from revision 0 by one line only: a delta against the parent (0) is small
                        t = t.substring(0, 100) + "changed " + i + "\n" + t.substring(100);
                        p1 = 0;
                    }
                    texts.add(t.getBytes(StandardCharsets.ISO_8859_1));
                    sw.addRevision("data/f.i", texts.get(i), p1, -1, i);
                }
                tx.commit();
            }
            Path store = repo.resolve(".hg/store/data");
            Revlog rl = Revlog.open(store.resolve("f.i"), store.resolve("f.d"));
            assertThat(rl.count()).isEqualTo(revs);
            for (int i = 0; i < revs; i++) {
                assertThat(rl.rawText(i)).as("rev " + i).isEqualTo(texts.get(i));
            }
            // Even-numbered revisions after revision 0 has been evicted from the cache (128 later) must still be stored as deltas against revision 0
            for (int i = 200; i < revs; i += 2) {
                assertThat(rl.storedLength(i)).as("rev " + i + " stored").isLessThan(2000);
            }
            TestHg.Out v = TestHg.run(repo, "verify", "-q");
            assertThat(v.rc()).as(v.out()).isZero();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
