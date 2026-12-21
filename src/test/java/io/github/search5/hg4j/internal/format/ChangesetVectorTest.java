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
package io.github.search5.hg4j.internal.format;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.TestRepos;
import io.github.search5.hg4j.internal.revlog.NodeHash;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.store.RepoLayout;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.Hex;
import vectors.Json;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * S01 7.1, 8.1: parses the changesets and manifests of the reference repositories and compares them with the expected output (first reference: 246 changeset lines,
 * 57 manifest lines; second reference: 318 changesets, 140 manifests), then re-serializes the parsed values and checks that the original text is reproduced.
 */
class ChangesetVectorTest {
    private static void run(Path dir, List<Map<String, Object>> rows, int wantChangesets, int wantManifests)
            throws Exception {
        int cs = 0;
        int mf = 0;
        List<String> bad = new ArrayList<>();
        String current = null;
        RepoLayout layout = null;
        Revlog changelog = null;
        Revlog manifestLog = null;
        for (Map<String, Object> r : rows) {
            String kind = Json.str(r.get("k"));
            if (!kind.equals("changeset") && !kind.equals("manifest")) {
                continue;
            }
            String repo = Json.str(r.get("repo"));
            if (repo.equals("tree")) {
                continue;
            }
            if (!repo.equals(current)) {
                layout = RepoLayout.open(dir.resolve(repo));
                changelog = Revlog.open(layout.storeDir().resolve("00changelog.i"), layout.storeDir().resolve("00changelog.d"));
                manifestLog = Revlog.open(layout.storeDir().resolve("00manifest.i"), layout.storeDir().resolve("00manifest.d"));
                current = repo;
            }
            int rev = (int) Json.num(r.get("rev"));
            String where = repo + " " + kind + " " + rev;
            try {
                if (kind.equals("changeset")) {
                    cs++;
                    byte[] text = changelog.rawText(rev);
                    if (!Hex.encode(text).equals(Json.str(r.get("text")))) {
                        bad.add(where + " 글");
                        continue;
                    }
                    ChangesetData d = ChangesetCodec.parse(text);
                    if (!d.manifest().equals(Json.str(r.get("manifest"))) || d.time() != Json.num(r.get("time"))
                            || d.tz() != Json.num(r.get("tz")) || !Hex.encode(d.user()).equals(Json.str(r.get("user")))
                            || !Hex.encode(d.description()).equals(Json.str(r.get("desc")))) {
                        bad.add(where + " 칸");
                        continue;
                    }
                    List<String> files = new ArrayList<>();
                    d.files().forEach(f -> files.add(Hex.encode(f)));
                    if (!files.equals(Json.list(r.get("files")))) {
                        bad.add(where + " 파일");
                        continue;
                    }
                    List<String> ex = new ArrayList<>();
                    d.extra().forEach(e -> ex.add(Hex.encode(e.key()) + ":" + Hex.encode(e.value())));
                    List<String> wantEx = new ArrayList<>();
                    for (Object e : Json.list(r.get("extra"))) {
                        wantEx.add(Json.str(Json.list(e).get(0)) + ":" + Json.str(Json.list(e).get(1)));
                    }
                    if (!ex.equals(wantEx)) {
                        bad.add(where + " extra " + ex + " " + wantEx);
                        continue;
                    }
                    List<byte[]> shuffledFiles = new ArrayList<>(d.files());
                    Collections.reverse(shuffledFiles);
                    List<ExtraEntry> shuffledExtra = new ArrayList<>(d.extra());
                    Collections.reverse(shuffledExtra);
                    byte[] again = ChangesetCodec.serialize(new ChangesetData(d.manifest(), d.user(), d.time(), d.tz(),
                            shuffledExtra, shuffledFiles, d.description()));
                    if (!Hex.encode(again).equals(Json.str(r.get("text")))) {
                        bad.add(where + " 다시 만든 글");
                    }
                    byte[] zero = new byte[20];
                    if (!Hex.encode(NodeHash.of(zero, zero, text)).equals(Hex.encode(
                            java.security.MessageDigest.getInstance("SHA-1").digest(concat(new byte[40], text))))) {
                        bad.add(where + " node 해시");
                    }
                } else {
                    mf++;
                    // look up the manifest referenced by the changelog revision and parse it
                    ChangesetData d = ChangesetCodec.parse(changelog.rawText(rev));
                    int mrev = manifestLog.find(Hex.decode(d.manifest()));
                    List<ManifestEntry> got = mrev < 0 ? List.of() : ManifestCodec.parse(manifestLog.rawText(mrev));
                    List<String> g = new ArrayList<>();
                    got.forEach(e -> g.add(Hex.encode(e.path()) + ":" + e.node() + ":" + e.flag()));
                    List<String> want = new ArrayList<>();
                    for (Object e : Json.list(r.get("entries"))) {
                        List<Object> l = Json.list(e);
                        want.add(Json.str(l.get(0)) + ":" + Json.str(l.get(1)) + ":" + Json.str(l.get(2)));
                    }
                    if (!g.equals(want)) {
                        bad.add(where + " manifest 항목");
                        continue;
                    }
                    List<ManifestEntry> rev2 = new ArrayList<>(got);
                    Collections.reverse(rev2);
                    if (mrev >= 0 && !java.util.Arrays.equals(ManifestCodec.serialize(rev2), manifestLog.rawText(mrev))) {
                        bad.add(where + " manifest 다시 만든 글");
                    }
                }
            } catch (Exception e) {
                bad.add(where + " " + e);
            }
        }
        assertThat(cs).isEqualTo(wantChangesets);
        assertThat(mf).isEqualTo(wantManifests);
        assertThat(bad).as("틀린 %d, 앞의 예: %s", bad.size(), bad.stream().limit(3).toList()).isEmpty();
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] r = java.util.Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }

    @Test
    void 기본_저장소_changeset_241개와_manifest_52개_tree_제외() throws Exception {
        Path dir = TestRepos.s01Repos();
        try {
            run(dir, Vectors.jsonl("S01", "expected.jsonl.xz"), 241, 52);
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void 보완_저장소_changeset_318개와_manifest_140개() throws Exception {
        Path dir = TestRepos.s01Repos2();
        try {
            run(dir, Vectors.jsonl("S01", "expected2.jsonl.xz"), 318, 140);
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
