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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.internal.TestHg;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.Json;
import vectors.SafeFiles;
import vectors.Vectors;

/** Reference vectors S10 B-67f, B-67g, B-67i and B-67j ({@code vectors/S10/hidden.json}, {@code hidden-extra.json}); the hidden-revision messages must match hg's. */
@Tag("slow")
class HiddenReplacementVectorTest {
    private static final String HINT = "\n(use --hidden to access hidden revisions)";

    private static int num(Object o) {
        return ((Number) o).intValue();
    }

    private static String node(HiddenReplacementFixture f, Object ref) {
        return ref instanceof String s ? s : f.nodes[num(ref)];
    }

    private static String fill(HiddenReplacementFixture f, String text) {
        for (int r = f.nodes.length - 1; r >= 0; r--) {
            text = text.replace("<" + r + ">", f.nodes[r].substring(0, 12));
        }
        return text.replace("abort: ", "") + HINT;
    }

    private static Set<Integer> revs(Object list) {
        Set<Integer> out = new HashSet<>();
        if (list != null) {
            for (Object o : Json.list(list)) {
                out.add(num(o));
            }
        }
        return out;
    }

    @Test
    void S10_B_67f_B_67g_정답_장면의_글이_hg_와_같다() throws Exception {
        assumeTrue(TestHg.available());
        var work = SafeFiles.newTempDir("hidrep");
        try {
            HiddenReplacementFixture f = new HiddenReplacementFixture(work.resolve("r"), 101);
            List<String> wrong = new ArrayList<>();
            int checked = 0;
            for (var e : Json.map(Vectors.json("S10", "hidden.json")).entrySet()) {
                Map<String, Object> scene = Json.map(e.getValue());
                f.clearMarkers();
                for (Object o : Json.list(scene.get("markers"))) {
                    List<?> m = Json.list(o);
                    List<String> succ = new ArrayList<>();
                    for (Object s : Json.list(m.get(1))) {
                        succ.add(node(f, s));
                    }
                    f.marker(node(f, m.get(0)), succ);
                }
                Map<Integer, Integer> phases = new HashMap<>();
                revs(scene.get("secret")).forEach(r -> phases.put(r, 2));
                RepoState st = f.state(Set.of(), phases);
                for (var a : Json.map(scene.get("answers")).entrySet()) {
                    int rev = Integer.parseInt(a.getKey());
                    String want = fill(f, (String) Json.map(a.getValue()).get("text"));
                    String got = HiddenText.message(st, rev, a.getKey(), true);
                    checked++;
                    if (!want.equals(got)) {
                        wrong.add(e.getKey() + " rev " + rev + ": " + got + " / " + want);
                    }
                }
            }
            assertThat(wrong).isEmpty();
            assertThat(checked).isEqualTo(87);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void S10_B_67i_phase_로_감춘_것과_모르는_node_와_public_대체() throws Exception {
        assumeTrue(TestHg.available());
        var work = SafeFiles.newTempDir("hidext");
        try {
            HiddenReplacementFixture f = new HiddenReplacementFixture(work.resolve("r"), 5);
            List<String> wrong = new ArrayList<>();
            int checked = 0;
            for (var e : Json.map(Vectors.json("S10", "hidden-extra.json")).entrySet()) {
                Map<String, Object> scene = Json.map(e.getValue());
                f.clearMarkers();
                Map<Integer, Integer> phases = new HashMap<>();
                if (scene.containsKey("phase")) {
                    int phase = num(scene.get("phase"));
                    int target = phase == 32 ? 1 : 3;
                    phases.put(target, phase);
                    Object m = scene.get("marker");
                    if (m instanceof List<?> succ) {
                        f.marker(f.nodes[target], succ.stream().map(s -> node(f, s)).toList());
                    } else if (Boolean.TRUE.equals(m)) {
                        f.marker(f.nodes[target], List.of(f.nodes[2]));
                    }
                } else {
                    for (Object o : Json.list(scene.get("markers"))) {
                        List<?> m = Json.list(o);
                        f.marker(node(f, m.get(0)), Json.list(m.get(1)).stream().map(s -> node(f, s)).toList());
                    }
                }
                RepoState st = f.state(revs(scene.get("public")), phases);
                for (var a : Json.map(scene.get("answers")).entrySet()) {
                    Map<String, Object> answer = Json.map(a.getValue());
                    int rev = a.getKey().equals("hex12") ? (num(scene.get("phase")) == 32 ? 1 : 3) : Integer.parseInt(a.getKey());
                    if (num(answer.get("status")) == 0) {
                        assertThat(st.isHidden(rev)).as(e.getKey()).isFalse();
                        continue;
                    }
                    String given = a.getKey().equals("hex12") ? f.nodes[rev].substring(0, 12) : a.getKey();
                    String want = fill(f, (String) Json.list(answer.get("text")).get(0));
                    for (boolean secret : new boolean[] {true, false}) {
                        String got = HiddenText.message(st, rev, given, secret);
                        checked++;
                        if (!st.isHidden(rev) || !want.equals(got)) {
                            wrong.add(e.getKey() + " " + a.getKey() + " " + secret + ": " + got + " / " + want);
                        }
                    }
                }
            }
            assertThat(wrong).isEmpty();
            assertThat(checked).isGreaterThan(40);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** Messages of the default revision range (the B-67j example). In the expected values, {@code <n>} stands for the 12-character short node of rev n. */
    @Test
    void S10_B_67j_secret_대체를_먼저_뺀_뒤_판정한다() throws Exception {
        assumeTrue(TestHg.available());
        var work = SafeFiles.newTempDir("hidsec");
        try {
            HiddenReplacementFixture f = new HiddenReplacementFixture(work.resolve("r"), 11);
            Map<String, String> server = Map.of(
                    "secret-split10-two", " was split as: <11>, <10> and 6 more",
                    "secret-split3-two", " was rewritten as: <3>",
                    "secret-split3-all", " is pruned",
                    "secret-div-3sets", " has diverged",
                    "secret-subset-big", " was split as: <3>, <2>");
            Map<String, Object> all = Json.map(Vectors.json("S10", "hidden.json"));
            for (var e : server.entrySet()) {
                Map<String, Object> scene = Json.map(all.get(e.getKey()));
                f.clearMarkers();
                for (Object o : Json.list(scene.get("markers"))) {
                    List<?> m = Json.list(o);
                    f.marker(node(f, m.get(0)), Json.list(m.get(1)).stream().map(s -> node(f, s)).toList());
                }
                Map<Integer, Integer> phases = new HashMap<>();
                revs(scene.get("secret")).forEach(r -> phases.put(r, 2));
                RepoState st = f.state(Set.of(), phases);
                assertThat(HiddenText.message(st, 1, "1", false)).as(e.getKey())
                        .isEqualTo(fill(f, "hidden revision '1'" + e.getValue()));
                // A message about a visible secret revision mentions neither its phase nor any replacement relation (B-67e)
                int secret = revs(scene.get("secret")).iterator().next();
                assertThat(HiddenText.message(st, secret, "x", false)).isEqualTo("hidden revision 'x' is pruned" + HINT);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
