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
package io.github.search5.hg4j.internal.store;

import io.github.search5.hg4j.internal.error.RepoFormatException;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.TestRepos;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.Json;
import vectors.SafeFiles;
import vectors.Vectors;

/** S01 sections 1 and 15: opens the reference repositories and compares the requirement list and store directory (10 open cases plus 38). */
class RepoLayoutVectorTest {
    @Test
    void 기본_저장소_열기는_요구_목록이_정답과_같다() throws Exception {
        Path dir = TestRepos.s01Repos();
        try {
            int n = 0;
            List<String> bad = new ArrayList<>();
            for (Map<String, Object> r : Vectors.jsonl("S01", "expected.jsonl.xz")) {
                if (!"repo".equals(r.get("k"))) {
                    continue;
                }
                n++;
                String name = Json.str(r.get("repo"));
                if (name.equals("tree")) {
                    continue; // deferred format (treemanifest): the rejection is checked in the test below
                }
                List<String> want = Json.list(r.get("requires")).stream().map(Json::str).toList();
                try {
                    RepoLayout l = RepoLayout.open(dir.resolve(name));
                    if (!List.copyOf(l.requirements()).equals(want)) {
                        bad.add(name + " " + l.requirements());
                    }
                } catch (Exception e) {
                    bad.add(name + " " + e);
                }
            }
            assertThat(n).isEqualTo(10);
            assertThat(bad).isEmpty();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void treemanifest_저장소는_거절한다() throws Exception {
        Path dir = TestRepos.s01Repos();
        try {
            RepoFormatException e = org.junit.jupiter.api.Assertions.assertThrows(RepoFormatException.class,
                    () -> RepoLayout.open(dir.resolve("tree")));
            assertThat(e.kind()).isEqualTo(HgErrorKind.UNSUPPORTED_REQUIREMENT);
            assertThat(e.getMessage()).contains("treemanifest");
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void 보완_저장소_38개의_요구와_store_폴더가_정답과_같다() throws Exception {
        Path dir = TestRepos.s01Repos2();
        try {
            int n = 0;
            List<String> bad = new ArrayList<>();
            for (Map<String, Object> r : Vectors.jsonl("S01", "expected2.jsonl.xz")) {
                if (!"repo".equals(r.get("k"))) {
                    continue;
                }
                n++;
                String name = Json.str(r.get("repo"));
                List<String> want = Json.list(r.get("requires")).stream().map(Json::str).toList();
                try {
                    RepoLayout l = RepoLayout.open(dir.resolve(name));
                    if (!List.copyOf(l.requirements()).equals(want)) {
                        bad.add(name + " 요구 " + l.requirements());
                    }
                    Path wantStore = dir.resolve(Json.str(r.get("store"))).toRealPath();
                    if (!l.storeDir().toRealPath().equals(wantStore)) {
                        bad.add(name + " store " + l.storeDir());
                    }
                    if (!l.hgDir().toRealPath().equals(dir.resolve(name).resolve(".hg").toRealPath())) {
                        bad.add(name + " hgDir " + l.hgDir());
                    }
                } catch (Exception e) {
                    bad.add(name + " " + e);
                }
            }
            assertThat(n).isEqualTo(38);
            assertThat(bad).isEmpty();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
