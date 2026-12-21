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
package io.github.search5.hg4j.internal.exchange;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.store.StoreFiles;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import vectors.Json;

/** Replays the reference apply vectors (deferred cases excluded): deltas are resolved and the resulting nodes compared; missing delta bases are read from the repository (S04 E-33, E-36). Library rejections are covered by {@code GaptS04RulesTest}. */
class ChangegroupApplyVectorTest {
    static BundleDumper.Resolver resolverFor(Path repo) throws IOException {
        RepoLayout layout = RepoLayout.open(repo);
        return (kind, name, node) -> {
            Path index;
            Path data;
            switch (kind) {
                case CHANGELOG -> {
                    index = layout.storeDir().resolve("00changelog.i");
                    data = layout.storeDir().resolve("00changelog.d");
                }
                case MANIFEST -> {
                    index = layout.storeDir().resolve("00manifest.i");
                    data = layout.storeDir().resolve("00manifest.d");
                }
                default -> {
                    byte[] idx = StoreFiles.filelogIndex(layout, name);
                    index = StoreFiles.resolve(layout, idx);
                    data = StoreFiles.resolve(layout, StoreFiles.dataName(layout, idx));
                }
            }
            Revlog rl = Revlog.open(index, data);
            int rev = rl.find(node);
            if (rev < 0) {
                throw new IOException("missing delta base " + new String(name, StandardCharsets.ISO_8859_1));
            }
            return rl.rawText(rev);
        };
    }

    @Test
    void applyMatchesAllVectors() throws IOException {
        Map<String, Object> apply = S04Vectors.map("apply");
        List<String> failures = new ArrayList<>();
        int total = 0;
        for (Map.Entry<String, Object> e : new TreeMap<>(apply).entrySet()) {
            if (S04Vectors.held(e.getKey())) {
                continue;
            }
            total++;
            Map<String, Object> v = Json.map(e.getValue());
            String want = Json.str(v.get("lines"));
            String got;
            try (InputStream in = S04Vectors.open(e.getKey())) {
                got = String.join("\n", BundleDumper.apply(in, resolverFor(S04Vectors.repo(Json.str(v.get("repo"))))));
            } catch (Exception ex) {
                got = "err " + ex;
            }
            if (!want.equals(got)) {
                failures.add(e.getKey() + " " + BundleDumpVectorTest.firstDiff(want, got));
            }
        }
        System.out.println("S04 apply: " + (total - failures.size()) + " / " + total);
        // The spec lists 31 vectors, but after the replayer's deferral rules (tree, cg04 included) 34 - 4 = 30 remain
        assertThat(total).isEqualTo(30);
        assertThat(failures).isEmpty();
    }
}
