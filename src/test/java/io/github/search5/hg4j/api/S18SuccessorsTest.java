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

import static io.github.search5.hg4j.api.S18Support.B;
import static io.github.search5.hg4j.api.S18Support.S;
import static io.github.search5.hg4j.api.S18Support.V;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.HgScope;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.Phase;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.RevisionSelector.Any;
import io.github.search5.hg4j.RevisionSelector.Rev;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.model.ObsNode;
import io.github.search5.hg4j.model.PredecessorsResult;
import io.github.search5.hg4j.model.SuccessorFate;
import io.github.search5.hg4j.model.SuccessorsResult;
import io.github.search5.hg4j.server.ObsMarker;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** S18 U6, U7: {@code hg.successors()} and {@code hg.predecessors()} (RT-40 to RT-58, RT-65, RT-67, RT-69, RT-70). Expected answers are the hg observations (observed-evolve-queries and others) and the specification tables. */
class S18SuccessorsTest {
    private static Path root;
    private static final Map<String, Map<NodeId, Integer>> REVS = new HashMap<>();

    @BeforeAll
    static void setUp() throws Exception {
        root = S18Support.copy("r", "r4", "r4b", "r8", "r9", "e2");
    }

    @AfterAll
    static void tearDown() throws Exception {
        S18Support.delete(root);
    }

    private static Hg hg(String repo, HgScope scope) throws Exception {
        return S18Support.open(root, repo, scope);
    }

    private static synchronized Map<NodeId, Integer> revs(String repo) throws Exception {
        Map<NodeId, Integer> m = REVS.get(repo);
        if (m == null) {
            m = new HashMap<>();
            try (Hg all = hg(repo, B)) {
                for (int i = 0;; i++) {
                    try {
                        m.put(all.resolve().setSelector(new Rev(i)).call(), i);
                    } catch (HgLookupException e) {
                        break;
                    }
                }
            }
            REVS.put(repo, m);
        }
        return m;
    }

    private static String rv(String repo, NodeId n) throws Exception {
        Integer r = revs(repo).get(n);
        return r == null ? "?" + n.toHex().substring(0, 6) : r.toString();
    }

    private static List<Integer> ids(String repo, List<ObsNode> l) throws Exception {
        List<Integer> out = new ArrayList<>();
        for (ObsNode n : l) {
            out.add(revs(repo).get(n.node()));
        }
        return out;
    }

    private static List<String> mk(String repo, List<ObsMarker> l) throws Exception {
        List<String> out = new ArrayList<>();
        for (ObsMarker m : l) {
            StringBuilder sb = new StringBuilder(rv(repo, m.precursor())).append(">");
            for (int i = 0; i < m.successors().size(); i++) {
                sb.append(i > 0 ? "," : "").append(rv(repo, m.successors().get(i)));
            }
            out.add(sb.toString());
        }
        return out;
    }

    private static SuccessorsResult succ(String repo, HgScope sc, int rev) throws Exception {
        try (Hg h = hg(repo, sc)) {
            return h.successors().setRevision(new Rev(rev)).call();
        }
    }

    private static PredecessorsResult pred(String repo, HgScope sc, int rev) throws Exception {
        try (Hg h = hg(repo, sc)) {
            return h.predecessors().setRevision(new Rev(rev)).call();
        }
    }

    private static List<List<Integer>> finals(String repo, SuccessorsResult r) throws Exception {
        List<List<Integer>> out = new ArrayList<>();
        for (List<ObsNode> one : r.finalSets()) {
            out.add(ids(repo, one));
        }
        return out;
    }

    @Test
    void rt40And41FateAndFinalSets() throws Exception {
        Object[][] rows = {
            {2, SuccessorFate.REWRITTEN, "[[3]]"}, {7, SuccessorFate.PRUNED, "[]"}, {8, SuccessorFate.SPLIT, "[[9, 10]]"},
            {11, SuccessorFate.DIVERGED, "[[12], [13]]"}, {17, SuccessorFate.REWRITTEN, "[[18]]"},
            {19, SuccessorFate.PRUNED, "[]"}, {25, SuccessorFate.REWRITTEN, "[[27]]"}, {26, SuccessorFate.REWRITTEN, "[[27]]"},
            {28, SuccessorFate.PRUNED, "[]"}, {30, SuccessorFate.REWRITTEN, "[[32]]"}, {3, SuccessorFate.NONE, "[]"},
            {4, SuccessorFate.REWRITTEN, "[[6]]"}, {14, SuccessorFate.REWRITTEN, "[[16]]"}, {20, SuccessorFate.REWRITTEN, "[[21]]"},
        };
        for (Object[] row : rows) {
            SuccessorsResult r = succ("r", B, (Integer) row[0]);
            assertThat(r.fate()).as("rev " + row[0]).isEqualTo(row[1]);
            assertThat(finals("r", r).toString()).as("rev " + row[0]).isEqualTo(row[2]);
        }
        assertThat(succ("r4", B, 0).fate()).isEqualTo(SuccessorFate.NONE);
        assertThat(succ("e2", B, 1).fate()).isEqualTo(SuccessorFate.PRUNED);
        assertThat(succ("e2", B, 1).finalSets()).isEmpty();
        SuccessorsResult e3 = succ("e2", B, 3);
        assertThat(e3.fate()).isEqualTo(SuccessorFate.REWRITTEN);
        assertThat(finals("e2", e3)).containsExactly(List.of(4));
        assertThat(mk("e2", e3.markers())).containsExactly("3>", "3>4");
        // 17 fails in V and S because its target is hidden
        for (HgScope sc : new HgScope[] {V, S}) {
            assertThatThrownBy(() -> succ("r", sc, 17)).isInstanceOfSatisfying(HgLookupException.class,
                    e -> assertThat(e.kind()).isEqualTo(HgErrorKind.HIDDEN));
        }
    }

    @Test
    void rt42MarkerFields() throws Exception {
        SuccessorsResult r2 = succ("r", B, 2);
        assertThat(r2.markers()).hasSize(1);
        ObsMarker m = r2.markers().get(0);
        assertThat(rv("r", m.precursor())).isEqualTo("2");
        assertThat(m.flags()).isZero();
        assertThat(m.time()).isEqualTo(2000.0);
        assertThat(m.tzSeconds()).isZero();
        assertThat(m.parents()).isNull();
        assertThat(m.metadata()).hasSize(1);
        assertThat(m.metadata().get(0).getKey()).isEqualTo("user");
        assertThat(m.metadata().get(0).getValue()).isEqualTo("m <m@x>");
        ObsMarker m25 = succ("r", B, 25).markers().get(0);
        assertThat(m25.time()).isEqualTo(2020.0);
        assertThat(m25.parents()).hasSize(1);
        assertThat(rv("r", m25.parents().get(0))).isEqualTo("1");
        ObsMarker m26 = succ("r", B, 26).markers().get(0);
        assertThat(m26.flags()).isEqualTo(1);
        assertThat(m26.time()).isEqualTo(2021.0);
    }

    @Test
    void rt43ObsstoreOrder() throws Exception {
        SuccessorsResult r = succ("r8", B, 33);
        assertThat(mk("r8", r.markers())).containsExactly("33>35", "33>34");
        assertThat(r.markers().get(0).time()).isEqualTo(9000.0);
        assertThat(r.markers().get(1).time()).isEqualTo(8000.0);
        assertThat(r.fate()).isEqualTo(SuccessorFate.SPLIT);
        assertThat(finals("r8", r)).containsExactly(List.of(36, 35));
        assertThat(ids("r8", r.immediate())).containsExactly(34, 35);
    }

    @Test
    void rt44AllAndRt45Predecessors() throws Exception {
        Object[][] all = {{2, "[3]"}, {25, "[26, 27]"}, {4, "[5, 6]"}, {8, "[9, 10]"}, {28, "[28, 29]"}, {30, "[32]"}, {19, "[]"}};
        for (Object[] row : all) {
            assertThat(ids("r", succ("r", B, (Integer) row[0]).all()).toString()).as("rev " + row[0]).isEqualTo(row[1]);
        }
        for (HgScope sc : new HgScope[] {V, S}) {
            SuccessorsResult r = succ("r9", sc, 33);
            assertThat(ids("r9", r.all())).containsExactly(35);
            assertThat(r.immediate()).isEmpty();
        }
        SuccessorsResult b33 = succ("r9", B, 33);
        assertThat(ids("r9", b33.all())).containsExactly(34, 35);
        assertThat(ids("r9", b33.immediate())).containsExactly(34);

        assertThat(ids("r", pred("r", B, 3).immediate())).containsExactly(2);
        assertThat(ids("r", pred("r", B, 3).all())).containsExactly(2);
        for (HgScope sc : new HgScope[] {V, S}) {
            assertThat(pred("r", sc, 3).immediate()).isEmpty();
            assertThat(pred("r", sc, 3).all()).isEmpty();
        }
        assertThat(ids("r", pred("r", B, 6).immediate())).containsExactly(5);
        assertThat(ids("r", pred("r", B, 27).immediate())).containsExactly(26);
        assertThat(ids("r", pred("r", B, 27).all())).containsExactly(25, 26);
        assertThat(ids("r", pred("r", B, 32).immediate())).containsExactly(30, 31);
        assertThat(mk("r", pred("r", B, 32).markers())).containsExactly("30>32", "31>32");
        assertThat(ids("r", pred("r", B, 10).immediate())).containsExactly(8);
        assertThat(ids("r", pred("r", B, 29).immediate())).containsExactly(28);
        PredecessorsResult p28 = pred("r", B, 28);
        assertThat(ids("r", p28.immediate())).containsExactly(29);
        assertThat(ids("r", p28.all())).containsExactly(28, 29);
        assertThat(mk("r", p28.markers())).containsExactly("29>28");
        PredecessorsResult p35 = pred("r9", B, 35);
        assertThat(ids("r9", p35.immediate())).containsExactly(34);
        assertThat(ids("r9", p35.all())).containsExactly(33, 34);
        for (HgScope sc : new HgScope[] {V, S}) {
            PredecessorsResult p = pred("r9", sc, 35);
            assertThat(p.immediate()).isEmpty();
            assertThat(ids("r9", p.all())).containsExactly(33);
        }
        SuccessorsResult cyc = succ("r", B, 28);
        assertThat(mk("r", cyc.markers())).containsExactly("28>29");
        assertThat(ids("r", cyc.immediate())).containsExactly(29);
    }

    @Test
    void rt47Rt52Rt67TargetHandling() throws Exception {
        assertThatThrownBy(() -> succ("r", V, 2)).isInstanceOfSatisfying(HgLookupException.class,
                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.HIDDEN));
        try (Hg v = hg("r", V); Hg b = hg("r", B)) {
            NodeId n18 = S18Support.node(b, 18);
            assertThatThrownBy(() -> v.successors().setRevision(new RevisionSelector.Node(n18)).call())
                    .isInstanceOfSatisfying(HgLookupException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.UNKNOWN));
            assertThatThrownBy(() -> v.successors().setRevision(new Rev(18)).call())
                    .isInstanceOfSatisfying(HgLookupException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.HIDDEN));
            NodeId n2 = S18Support.node(b, 2);
            SuccessorsResult a = b.successors().setRevision(n2).call();
            SuccessorsResult c = b.successors().setRevision(new Any(n2.toHex().substring(0, 12))).call();
            SuccessorsResult d = b.successors().setRevision(new Rev(2)).call();
            assertThat(a).isEqualTo(c);
            assertThat(a.node()).isEqualTo(n2);
            assertThat(d.node()).isEqualTo(n2);
            assertThat(a.markers()).hasSameSizeAs(d.markers());
            // RT-67
            assertThatThrownBy(() -> b.successors().call()).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> b.predecessors().call()).isInstanceOf(IllegalArgumentException.class);
            SuccessorsCommand cmd = b.successors().setRevision(n2);
            cmd.call();
            assertThatThrownBy(cmd::call).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> b.successors().setRevision(NodeId.fromHex("12".repeat(20))).call())
                    .isInstanceOfSatisfying(HgLookupException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.UNKNOWN));
            SuccessorsResult z = b.successors().setRevision(NodeId.zero()).call();
            assertThat(z.fate()).isEqualTo(SuccessorFate.NONE);
            assertThat(z.markers()).isEmpty();
            assertThat(z.all()).isEmpty();
            assertThatThrownBy(() -> b.successors().setLimit(0)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void rt53And65PartialMarkers() throws Exception {
        SuccessorsResult r19 = succ("r", B, 19);
        assertThat(r19.markers()).hasSize(1);
        assertThat(r19.markers().get(0).successors()).isEmpty();
        assertThat(r19.successorsPartial()).containsExactly(true);
        assertThat(r19.fate()).isEqualTo(SuccessorFate.PRUNED);
        SuccessorsResult r7 = succ("r", B, 7);
        assertThat(r7.markers().get(0).successors()).isEmpty();
        assertThat(r7.successorsPartial()).containsExactly(false);
        assertThat(r7.fate()).isEqualTo(SuccessorFate.PRUNED);
        assertThat(pred("r", B, 32).markers()).hasSize(2); // the marker of the nonexistent precursor 2222... is omitted
    }

    @Test
    void rt57PublicTarget() throws Exception {
        for (HgScope sc : S18Support.ALL) {
            SuccessorsResult r = succ("r4", sc, 0);
            assertThat(r.fate()).isEqualTo(SuccessorFate.NONE);
            assertThat(r.finalSets()).isEmpty();
            assertThat(mk("r4", r.markers())).containsExactly("0>3");
            assertThat(ids("r4", r.immediate())).containsExactly(3);
            assertThat(ids("r4", r.all())).containsExactly(3);
            assertThat(r.immediate().get(0).phase()).isEqualTo(Phase.DRAFT);
        }
        for (HgScope sc : new HgScope[] {V, S}) {
            PredecessorsResult p = pred("r4", sc, 3);
            assertThat(ids("r4", p.immediate())).containsExactly(0);
            assertThat(ids("r4", p.all())).containsExactly(0);
            assertThat(mk("r4", p.markers())).containsExactly("0>3");
            assertThat(p.immediate().get(0).phase()).isEqualTo(Phase.PUBLIC);
        }
        PredecessorsResult pb = pred("r4", B, 3);
        assertThat(ids("r4", pb.immediate())).containsExactly(0, 2);
        assertThat(ids("r4", pb.all())).containsExactly(0, 2);
        assertThat(mk("r4", pb.markers())).containsExactlyInAnyOrder("0>3", "2>3");
        assertThat(pb.immediate().get(1).hidden()).isTrue();
    }

    private static String line(String repo, SuccessorsResult r) throws Exception {
        return r.fate() + " m" + mk(repo, r.markers()) + " p" + r.successorsPartial() + " i" + ids(repo, r.immediate()) + " f"
                + finals(repo, r) + " a" + ids(repo, r.all());
    }

    @Test
    void rt58SecretChainsOnR4() throws Exception {
        assertThat(line("r4", succ("r4", B, 33))).isEqualTo("REWRITTEN m[33>34] p[false] i[34] f[[34]] a[34]");
        assertThat(line("r", succ("r", B, 17))).isEqualTo("REWRITTEN m[17>18] p[false] i[18] f[[18]] a[18]");
        assertThat(line("r4", succ("r4", B, 35))).contains("REWRITTEN").contains("f[[36]]");
        SuccessorsResult s37 = succ("r4", B, 37);
        assertThat(s37.fate()).isEqualTo(SuccessorFate.REWRITTEN);
        assertThat(finals("r4", s37)).containsExactly(List.of(39));
        assertThat(ids("r4", s37.immediate())).containsExactly(38);
        assertThat(ids("r4", s37.all())).containsExactly(38, 39);
        for (int rev : new int[] {35, 37}) {
            for (HgScope sc : new HgScope[] {V, S}) {
                assertThatThrownBy(() -> succ("r4", sc, rev)).isInstanceOfSatisfying(HgLookupException.class,
                        e -> assertThat(e.kind()).isEqualTo(HgErrorKind.HIDDEN));
            }
        }
        // 17 → 18: predecessors(18)
        assertThat(line2("r", pred("r", S, 18))).isEqualTo("m[] i[] a[]");
        assertThat(line2("r", pred("r", B, 18))).isEqualTo("m[17>18] i[17] a[17]");
        assertThatThrownBy(() -> pred("r", V, 18)).isInstanceOfSatisfying(HgLookupException.class,
                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.HIDDEN));
    }

    private static String line2(String repo, PredecessorsResult r) throws Exception {
        return "m" + mk(repo, r.markers()) + " i" + ids(repo, r.immediate()) + " a" + ids(repo, r.all());
    }

    @Test
    void rt58PinnedSecretsOnR4b() throws Exception {
        // D-18 (다): in V, a secret successor makes the result look like a real prune: PRUNED with everything empty
        for (int rev : new int[] {35, 37}) {
            assertThat(line("r4b", succ("r4b", V, rev))).isEqualTo("PRUNED m[] p[] i[] f[] a[]");
        }
        assertThat(line("r4b", succ("r4b", S, 35))).isEqualTo("REWRITTEN m[35>36] p[false] i[36] f[[36]] a[36]");
        assertThat(line("r4b", succ("r4b", B, 35))).isEqualTo("REWRITTEN m[35>36] p[false] i[36] f[[36]] a[36]");
        assertThat(line("r4b", succ("r4b", S, 37))).isEqualTo("REWRITTEN m[37>] p[true] i[] f[[39]] a[39]");
        assertThat(line("r4b", succ("r4b", B, 37))).isEqualTo("REWRITTEN m[37>38] p[false] i[38] f[[39]] a[38, 39]");
        assertThat(line2("r4b", pred("r4b", V, 39))).isEqualTo("m[] i[] a[]");
        assertThat(line2("r4b", pred("r4b", S, 39))).isEqualTo("m[] i[] a[37]");
        assertThat(line2("r4b", pred("r4b", B, 39))).isEqualTo("m[38>39] i[38] a[37, 38]");
        for (HgScope sc : new HgScope[] {S, B}) {
            assertThat(line2("r4b", pred("r4b", sc, 36))).isEqualTo("m[35>36] i[35] a[35]");
        }
        assertThatThrownBy(() -> pred("r4b", V, 36)).isInstanceOfSatisfying(HgLookupException.class,
                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.HIDDEN));
    }

    @Test
    void rt58SplitAndMidChainFilteredMarkers() throws Exception {
        Path tmp = S18Support.copy("r");
        try {
            Path repo = tmp.resolve("r");
            NodeId n6;
            NodeId n9;
            NodeId n10;
            NodeId n18;
            NodeId n21;
            try (Hg b = S18Support.open(tmp, "r", B)) {
                n6 = S18Support.node(b, 6);
                n9 = S18Support.node(b, 9);
                n10 = S18Support.node(b, 10);
                n18 = S18Support.node(b, 18);
                n21 = S18Support.node(b, 21);
            }
            S18Obs.append(repo, List.of(S18Obs.Rec.of(n6, 5000, n18, n21), S18Obs.Rec.of(n9, 5001, n10), S18Obs.Rec.of(n10, 5002, n18)));
            S18Obs.bookmark(repo, n6, "pinx");
            S18Obs.bookmark(repo, n9, "pina");
            S18Obs.bookmark(repo, n10, "pinb");
            Map<NodeId, Integer> rv = revs("r");
            // split: x(6) -> (18 secret, 21 visible)
            try (Hg v = S18Support.open(tmp, "r", V)) {
                SuccessorsResult x = v.successors().setRevision(new Rev(6)).call();
                assertThat(x.fate()).isEqualTo(SuccessorFate.PRUNED);
                assertThat(x.markers()).isEmpty();
                assertThat(x.successorsPartial()).isEmpty();
                assertThat(x.immediate()).isEmpty();
                assertThat(x.finalSets()).isEmpty();
                assertThat(x.all()).isEmpty();
                assertThat(x.finalSetsOverflow()).isFalse();
                // mid-chain: a(9) -> b(10), b -> c(18 secret)
                SuccessorsResult a = v.successors().setRevision(new Rev(9)).call();
                assertThat(a.fate()).isEqualTo(SuccessorFate.PRUNED);
                assertThat(mk("r", a.markers())).containsExactly("9>10");
                assertThat(ids("r", a.immediate())).containsExactly(10);
                assertThat(a.finalSets()).isEmpty();
                assertThat(ids("r", a.all())).containsExactly(10);
                SuccessorsResult bb = v.successors().setRevision(new Rev(10)).call();
                assertThat(line("r", bb)).isEqualTo("PRUNED m[] p[] i[] f[] a[]");
                assertThat(rv.get(n10)).isEqualTo(10);
            }
            for (HgScope sc : new HgScope[] {S, B}) {
                try (Hg h = S18Support.open(tmp, "r", sc)) {
                    SuccessorsResult x = h.successors().setRevision(new Rev(6)).call();
                    assertThat(x.fate()).isEqualTo(SuccessorFate.SPLIT);
                    assertThat(finals("r", x)).containsExactly(List.of(18, 21));
                    assertThat(ids("r", x.immediate())).containsExactly(18, 21);
                    SuccessorsResult a = h.successors().setRevision(new Rev(9)).call();
                    assertThat(a.fate()).isEqualTo(SuccessorFate.REWRITTEN);
                    assertThat(finals("r", a)).containsExactly(List.of(18));
                    assertThat(ids("r", a.all())).containsExactly(10, 18);
                    SuccessorsResult bb = h.successors().setRevision(new Rev(10)).call();
                    assertThat(line("r", bb)).isEqualTo("REWRITTEN m[10>18] p[false] i[18] f[[18]] a[18]");
                }
            }
        } finally {
            S18Support.delete(tmp);
        }
    }

    @Test
    void rt46NoSecretLeaksInVisibleScope() throws Exception {
        Object[][] repos = {{"r", new int[] {18, 22}}, {"r4", new int[] {33, 36, 38}}, {"r4b", new int[] {33, 36, 38}}};
        for (Object[] row : repos) {
            String repo = (String) row[0];
            List<String> secrets = new ArrayList<>();
            try (Hg b = hg(repo, B)) {
                for (int rev : (int[]) row[1]) {
                    NodeId n = S18Support.node(b, rev);
                    secrets.add(n.toHex());
                    secrets.add(n.toHex().substring(0, 12));
                }
            }
            int count = revs(repo).size();
            try (Hg v = hg(repo, V)) {
                for (int rev = 0; rev < count; rev++) {
                    SuccessorsResult s;
                    PredecessorsResult p;
                    try {
                        s = v.successors().setRevision(new Rev(rev)).call();
                        p = v.predecessors().setRevision(new Rev(rev)).call();
                    } catch (HgLookupException e) {
                        for (String sec : secrets) {
                            assertThat(e.getMessage()).doesNotContain(sec);
                        }
                        continue;
                    }
                    String text = s + " " + p;
                    for (String sec : secrets) {
                        assertThat(text).as(repo + " " + rev).doesNotContain(sec);
                    }
                    // D-18 (다): a PRUNED result with no markers has every list empty
                    if (s.fate() == SuccessorFate.PRUNED && s.markers().isEmpty()) {
                        assertThat(s.successorsPartial()).isEmpty();
                        assertThat(s.immediate()).isEmpty();
                        assertThat(s.finalSets()).isEmpty();
                        assertThat(s.all()).isEmpty();
                    }
                    if (s.fate() != SuccessorFate.NONE && s.fate() != SuccessorFate.PRUNED) {
                        assertThat(s.markers()).isNotEmpty();
                    }
                }
            }
        }
    }

    private static Hg limited(Path tmp, String repo, HgScope scope, int results, int visits) throws Exception {
        HgEnvironment env = HgEnvironment.builder().limits(HgLimits.builder().maxSuccessorResults(results).maxSuccessorVisits(visits).build())
                .build();
        return Hg.open(tmp.resolve(repo), OpenOptions.defaults().environment(env).scope(scope));
    }

    private static List<NodeId> allNodes(Path tmp, String repo) throws Exception {
        List<NodeId> out = new ArrayList<>();
        try (Hg b = S18Support.open(tmp, repo, B)) {
            for (int i = 0;; i++) {
                try {
                    out.add(S18Support.node(b, i));
                } catch (HgLookupException e) {
                    return out;
                }
            }
        }
    }

    @Test
    void rt48Limits() throws Exception {
        Path tmp = S18Support.copy("r");
        try {
            Path repo = tmp.resolve("r");
            List<NodeId> n = allNodes(tmp, "r");
            // case (가): a single chain through 33 revisions; from revision 0, all has 32 entries
            List<S18Obs.Rec> chain = new ArrayList<>();
            for (int i = 0; i < 32; i++) {
                chain.add(S18Obs.Rec.of(n.get(i), 6000 + i, n.get(i + 1)));
            }
            S18Obs.replace(repo, chain);
            try (Hg h = limited(tmp, "r", B, 32, 1000)) {
                assertThat(h.successors().setRevision(new Rev(0)).call().all()).hasSize(32);
            }
            try (Hg h = limited(tmp, "r", B, 31, 1000)) {
                assertThatThrownBy(() -> h.successors().setRevision(new Rev(0)).call()).isInstanceOfSatisfying(HgLimitException.class,
                        e -> assertThat(e.kind()).isEqualTo(HgErrorKind.RESOURCE));
            }
            try (Hg h = limited(tmp, "r", B, 1000, 1000)) {
                assertThatThrownBy(() -> h.successors().setRevision(new Rev(0)).setLimit(5).call())
                        .isInstanceOf(HgLimitException.class);
                assertThatThrownBy(() -> h.predecessors().setRevision(new Rev(32)).setLimit(5).call())
                        .isInstanceOf(HgLimitException.class);
            }
            // case (나): one visible marker plus many markers mentioning a secret: V gives an empty PRUNED result without a limit error, S hits the limit (the message carries neither the count nor a node)
            List<S18Obs.Rec> many = new ArrayList<>();
            many.add(S18Obs.Rec.of(n.get(3), 7000, n.get(4)));
            for (int i = 0; i < 300; i++) {
                many.add(S18Obs.Rec.of(n.get(3), 7001 + i, n.get(18)));
            }
            S18Obs.replace(repo, many);
            S18Obs.bookmark(repo, n.get(3), "pin3");
            try (Hg h = limited(tmp, "r", V, 10, 1000)) {
                SuccessorsResult r = h.successors().setRevision(new Rev(3)).call();
                assertThat(r.fate()).isEqualTo(SuccessorFate.PRUNED);
                assertThat(r.markers()).isEmpty();
            }
            try (Hg h = limited(tmp, "r", S, 10, 1000)) {
                assertThatThrownBy(() -> h.successors().setRevision(new Rev(3)).call()).isInstanceOfSatisfying(HgLimitException.class,
                        e -> assertThat(e.getMessage()).doesNotContain("301").doesNotContain(n.get(18).toHex()));
            }
            // case (다): the successors of a single marker total more than ten times the limit L
            List<NodeId> succs = new ArrayList<>(n.subList(4, 30));
            S18Obs.replace(repo, List.of(new S18Obs.Rec(n.get(3), succs, 0, 7000)));
            try (Hg h = limited(tmp, "r", B, 2, 1000)) {
                assertThatThrownBy(() -> h.successors().setRevision(new Rev(3)).call()).isInstanceOf(HgLimitException.class);
            }
            // case (라): an invisible chain: when the visit count of a chain leading through unknown nodes exceeds the limit, the result is RESOURCE even though it is empty
            List<S18Obs.Rec> invisible = new ArrayList<>();
            NodeId prev = n.get(3);
            for (int i = 0; i < 150; i++) {
                NodeId next = NodeId.fromHex(String.format("%040x", 0x5000 + i));
                invisible.add(S18Obs.Rec.of(prev, 8000 + i, next));
                prev = next;
            }
            S18Obs.replace(repo, invisible);
            try (Hg h = limited(tmp, "r", B, 1000, 100)) {
                assertThatThrownBy(() -> h.successors().setRevision(new Rev(3)).call()).isInstanceOfSatisfying(HgLimitException.class,
                        e -> assertThat(e.getMessage()).contains("visit limit").contains("100"));
            }
            try (Hg h = limited(tmp, "r", B, 1000, 1000)) {
                SuccessorsResult r = h.successors().setRevision(new Rev(3)).call();
                assertThat(r.all()).isEmpty();
                assertThat(r.fate()).isEqualTo(SuccessorFate.PRUNED);
            }
            // case (마): 64 and 65 final successor sets
            for (int count : new int[] {64, 65}) {
                List<S18Obs.Rec> pairs = new ArrayList<>();
                int made = 0;
                outer:
                for (int i = 4; i < 24; i++) {
                    for (int j = i + 1; j < 24; j++) {
                        pairs.add(S18Obs.Rec.of(n.get(3), 9000 + made, n.get(i), n.get(j)));
                        if (++made == count) {
                            break outer;
                        }
                    }
                }
                S18Obs.replace(repo, pairs);
                try (Hg h = limited(tmp, "r", B, 10000, 100000)) {
                    SuccessorsResult r = h.successors().setRevision(new Rev(3)).call();
                    assertThat(r.fate()).isEqualTo(SuccessorFate.DIVERGED);
                    assertThat(r.finalSetsOverflow()).isEqualTo(count == 65);
                    assertThat(r.finalSets()).hasSize(count == 65 ? 0 : 64);
                }
            }
            // case (바): the total number of elements in finalSets exceeds L
            S18Obs.replace(repo, List.of(new S18Obs.Rec(n.get(3), List.of(n.get(4), n.get(5), n.get(6)), 0, 1)));
            try (Hg h = limited(tmp, "r", B, 100, 1000)) {
                assertThat(h.successors().setRevision(new Rev(3)).call().finalSets()).hasSize(1);
            }
            try (Hg h = limited(tmp, "r", B, 100, 1000)) {
                assertThatThrownBy(() -> h.successors().setRevision(new Rev(3)).setLimit(2).call()).isInstanceOf(HgLimitException.class);
            }
        } finally {
            S18Support.delete(tmp);
        }
    }

    @Test
    void rt50TimeoutAndCancel() throws Exception {
        Path tmp = S18Support.copy("r");
        try {
            Path repo = tmp.resolve("r");
            List<NodeId> n = allNodes(tmp, "r");
            List<S18Obs.Rec> chain = new ArrayList<>();
            NodeId prev = n.get(3);
            for (int i = 0; i < 6000; i++) {
                NodeId next = NodeId.fromHex(String.format("%040x", 0x9000 + i));
                chain.add(S18Obs.Rec.of(prev, 100 + i, next));
                prev = next;
            }
            S18Obs.replace(repo, chain);
            try (Hg h = S18Support.open(tmp, "r", B)) {
                assertThatThrownBy(() -> h.successors().setRevision(new Rev(3)).setTimeout(java.time.Duration.ofNanos(1)).call())
                        .isInstanceOfSatisfying(HgLookupException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.TIMEOUT));
                Thread.currentThread().interrupt();
                try {
                    assertThatThrownBy(() -> h.successors().setRevision(new Rev(3)).call()).isInstanceOfSatisfying(
                            HgLookupException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CANCELLED));
                } finally {
                    Thread.interrupted();
                }
                assertThat(h.successors().setRevision(new Rev(3)).call().fate()).isEqualTo(SuccessorFate.PRUNED);
            }
        } finally {
            S18Support.delete(tmp);
        }
    }

    @Test
    void rt51Rt54Rt55ObsstoreStates() throws Exception {
        Path tmp = S18Support.copy("r");
        try {
            Path repo = tmp.resolve("r");
            List<NodeId> n = allNodes(tmp, "r");
            try (Hg h = S18Support.open(tmp, "r", B)) {
                assertThat(h.successors().setRevision(new Rev(6)).call().fate()).isEqualTo(SuccessorFate.NONE);
                S18Obs.append(repo, List.of(S18Obs.Rec.of(n.get(6), 9999, n.get(16))));
                SuccessorsResult r = h.successors().setRevision(new Rev(6)).call();
                assertThat(r.fate()).isEqualTo(SuccessorFate.REWRITTEN);
            }
            Files.delete(repo.resolve(".hg/store/obsstore"));
            try (Hg h = S18Support.open(tmp, "r", B)) {
                SuccessorsResult r = h.successors().setRevision(new Rev(2)).call();
                assertThat(r.fate()).isEqualTo(SuccessorFate.NONE);
                assertThat(r.markers()).isEmpty();
                assertThat(r.all()).isEmpty();
                assertThat(h.predecessors().setRevision(new Rev(3)).call().markers()).isEmpty();
            }
            Files.write(repo.resolve(".hg/store/obsstore"), new byte[0]);
            try (Hg h = S18Support.open(tmp, "r", B)) {
                assertThat(h.successors().setRevision(new Rev(2)).call().fate()).isEqualTo(SuccessorFate.NONE);
            }
            Files.write(repo.resolve(".hg/store/obsstore"), new byte[] {1, 0, 0, 0, 40, 1, 2, 3});
            assertThatThrownBy(() -> {
                try (Hg h = S18Support.open(tmp, "r", B)) {
                    h.successors().setRevision(new Rev(2)).call();
                }
            }).isInstanceOfSatisfying(io.github.search5.hg4j.errors.HgRepositoryException.class,
                    e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CORRUPT));
        } finally {
            S18Support.delete(tmp);
        }
    }

    @Test
    void rt70FateFollowsHiddenErrorTextNotObsfate() throws Exception {
        assertThat(succ("e2", B, 1).fate()).isEqualTo(SuccessorFate.PRUNED);
        assertThat(finals("r", succ("r", B, 4))).containsExactly(List.of(6));
        assertThat(mk("e2", succ("e2", B, 3).markers())).hasSize(2);
        assertThat(succ("e2", B, 3).fate()).isEqualTo(SuccessorFate.REWRITTEN);
    }
}
