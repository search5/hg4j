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
package io.github.search5.hg4j.internal.revlog;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.TestRepos;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.store.StoreFiles;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.Hex;
import vectors.Json;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * S01 sections 4 and 6: the expected answers for revlog index and content reads (987 of the 1010 revlog lines in expected, leaving out the 23 lines of the deferred tree repositories, and the 494 revlog lines in expected2).
 * One line = a revision list [rev, node, p1, p2, linkrev, flags, base, stored length, full length, content SHA-1, metadata].
 */
class RevlogVectorTest {
    private static String check(RepoLayout layout, Map<String, Object> row) throws Exception {
        byte[] idx = Hex.decode(Json.str(row.get("idx")));
        Path idxFile = StoreFiles.resolve(layout, idx);
        Path datFile = StoreFiles.resolve(layout, StoreFiles.dataName(layout, idx));
        Revlog rl = Revlog.open(idxFile, datFile);
        List<Object> revs = Json.list(row.get("revs"));
        if (rl.count() != revs.size()) {
            return "개정 수 " + rl.count() + " != " + revs.size();
        }
        boolean v0 = rl.version() == 0;
        boolean filelog = idx.length >= 3 && (new String(idx, 0, 3, StandardCharsets.ISO_8859_1).equals("dat")
                || new String(idx, 0, 3, StandardCharsets.ISO_8859_1).equals("dh/"));
        Filelog fl = Filelog.of(rl, false);
        for (Object o : revs) {
            List<Object> r = Json.list(o);
            int rev = (int) Json.num(r.get(0));
            String where = "rev " + rev + ": ";
            if (!Hex.encode(rl.node(rev)).equals(Json.str(r.get(1)))) {
                return where + "node";
            }
            if (rl.p1(rev) != Json.num(r.get(2)) || rl.p2(rev) != Json.num(r.get(3))) {
                return where + "부모 " + rl.p1(rev) + "," + rl.p2(rev);
            }
            if (rl.linkRev(rev) != Json.num(r.get(4)) || rl.flags(rev) != Json.num(r.get(5))
                    || rl.base(rev) != Json.num(r.get(6)) || rl.storedLength(rev) != Json.num(r.get(7))) {
                return where + "색인 칸 linkrev/flags/base/stored";
            }
            if (!v0 && rl.fullLength(rev) != Json.num(r.get(8))) {
                return where + "전체 길이 " + rl.fullLength(rev) + " != " + r.get(8);
            }
            String want = Json.str(r.get(9));
            String got;
            String meta = "";
            try {
                byte[] content = filelog ? fl.content(rev) : rl.rawText(rev);
                got = Hex.encode(MessageDigest.getInstance("SHA-1").digest(content));
                if (filelog) {
                    List<String> kv = new ArrayList<>();
                    for (Map.Entry<String, String> e : new java.util.TreeMap<>(fl.metadata(rev)).entrySet()) {
                        kv.add(Hex.encode(e.getKey().getBytes(StandardCharsets.UTF_8)) + "="
                                + Hex.encode(e.getValue().getBytes(StandardCharsets.UTF_8)));
                    }
                    meta = String.join(";", kv);
                }
            } catch (IOException e) {
                got = "censored";
            }
            if (!got.equals(want)) {
                return where + "내용 " + got + " != " + want;
            }
            List<String> wantMeta = new ArrayList<>();
            for (Object m : Json.list(r.get(10))) {
                wantMeta.add(Json.str(Json.list(m).get(0)) + "=" + Json.str(Json.list(m).get(1)));
            }
            if (!meta.equals(String.join(";", wantMeta))) {
                return where + "메타 " + meta + " != " + wantMeta;
            }
            if (rl.find(rl.node(rev)) != rev) {
                return where + "find";
            }
        }
        if (rl.find(new byte[20]) != -1 || rl.find(Hex.decode("f".repeat(40))) != -1) {
            return "없는 node 는 -1";
        }
        return null;
    }

    private static void run(Path dir, List<Map<String, Object>> rows, int expectedRevlogs) throws Exception {
        int n = 0;
        List<String> bad = new ArrayList<>();
        RepoLayout layout = null;
        String current = null;
        for (Map<String, Object> row : rows) {
            if (!"revlog".equals(row.get("k"))) {
                continue;
            }
            String repo = Json.str(row.get("repo"));
            if (repo.equals("tree")) {
                continue; // treemanifest is a deferred format, so it is not opened (F-6)
            }
            if (!repo.equals(current)) {
                layout = RepoLayout.open(dir.resolve(repo));
                current = repo;
            }
            n++;
            String err;
            try {
                err = check(layout, row);
            } catch (Exception e) {
                err = e.toString();
            }
            if (err != null) {
                bad.add(repo + " " + row.get("idx") + " " + err);
            }
        }
        assertThat(n).isEqualTo(expectedRevlogs);
        assertThat(bad).as("틀린 revlog %d / %d, 앞의 예: %s", bad.size(), n, bad.stream().limit(3).toList()).isEmpty();
    }

    @Test
    void 기본_저장소의_revlog_987개_tree_제외() throws Exception {
        Path dir = TestRepos.s01Repos();
        try {
            run(dir, Vectors.jsonl("S01", "expected.jsonl.xz"), 987);
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void 보완_저장소의_revlog_494개_판0_옛배치_share_포함() throws Exception {
        Path dir = TestRepos.s01Repos2();
        try {
            run(dir, Vectors.jsonl("S01", "expected2.jsonl.xz"), 494);
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
