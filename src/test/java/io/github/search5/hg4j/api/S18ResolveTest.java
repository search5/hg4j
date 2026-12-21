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

import io.github.search5.hg4j.HgScope;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.RevisionSelector.Any;
import io.github.search5.hg4j.RevisionSelector.HexPrefix;
import io.github.search5.hg4j.RevisionSelector.Name;
import io.github.search5.hg4j.RevisionSelector.Node;
import io.github.search5.hg4j.RevisionSelector.Rev;
import io.github.search5.hg4j.model.Changeset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** S18 U2: scope-dependent name resolution, tip and revision numbers (RT-5 to RT-15, RT-26 to RT-30, RT-66). Expected answers are the hg 7.2 observations in vectors/S18/observed-resolve.txt and related files. */
class S18ResolveTest {
    private static Path root;

    @BeforeAll
    static void setUp() throws Exception {
        root = S18Support.copy("r", "r2", "r2u", "r3", "r4", "r5", "r6", "r7", "r10");
    }

    @AfterAll
    static void tearDown() throws Exception {
        S18Support.delete(root);
    }

    private static Hg hg(String repo, HgScope scope) throws Exception {
        return S18Support.open(root, repo, scope);
    }

    private static String hint(String head) {
        return head + "\n(use --hidden to access hidden revisions)";
    }

    private static void expect(String repo, HgScope scope, RevisionSelector sel, String kind, String msg) throws Exception {
        try (Hg h = hg(repo, scope)) {
            assertThat(S18Support.kind(h, sel)).as(repo + " " + scope + " " + sel).isEqualTo(kind);
            if (msg != null) {
                assertThat(S18Support.message(h, sel)).as(repo + " " + scope + " " + sel).isEqualTo(msg);
            }
        }
    }

    private static void expectRev(String repo, HgScope scope, RevisionSelector sel, int rev) throws Exception {
        try (Hg h = hg(repo, scope); Hg all = hg(repo, B)) {
            NodeId got = h.resolve().setSelector(sel).call();
            assertThat(got).as(repo + " " + scope + " " + sel).isEqualTo(S18Support.node(all, rev));
        }
    }

    @Test
    void rt5VisibleCounts() throws Exception {
        Set<Integer> v = Set.of(0, 1, 3, 4, 5, 6, 9, 10, 12, 13, 14, 15, 16, 20, 21, 23, 24, 27, 32);
        try (Hg all = hg("r", B)) {
            List<NodeId> nodes = new ArrayList<>();
            for (int r = 0; r <= 32; r++) {
                nodes.add(S18Support.node(all, r));
            }
            for (HgScope sc : S18Support.ALL) {
                try (Hg h = hg("r", sc)) {
                    Map<NodeId, Changeset> got = h.changesets().setNodes(nodes).call();
                    int expected = sc == V ? 19 : sc == S ? 21 : 33;
                    assertThat(got).as(sc.toString()).hasSize(expected);
                    for (int r = 0; r <= 32; r++) {
                        boolean vis = sc == B || v.contains(r) || sc == S && (r == 18 || r == 22);
                        assertThat(got.containsKey(nodes.get(r))).as(sc + " rev " + r).isEqualTo(vis);
                    }
                }
            }
        }
    }

    @Test
    void rt6NumbersAndRt14Messages() throws Exception {
        Object[][] hidden = {
            {2, "was rewritten as: 10e61f881bf7", "was rewritten as: 10e61f881bf7"},
            {7, "is pruned", "is pruned"},
            {8, "was split as: 7e5bbf4d7e58, 6855adcfb36d", "was split as: 7e5bbf4d7e58, 6855adcfb36d"},
            {11, "has diverged", "has diverged"},
            {17, "is pruned", "was rewritten as: 20224ad996d7"},
            {19, "is pruned", "is pruned"},
            {25, "was rewritten as: 94cb10121ba3", "was rewritten as: 94cb10121ba3"},
            {28, "is pruned", "is pruned"},
            {30, "was rewritten as: 14546121299d", "was rewritten as: 14546121299d"},
        };
        for (Object[] h : hidden) {
            int r = (Integer) h[0];
            expect("r", V, new Rev(r), "HIDDEN", hint("hidden revision '" + r + "' " + h[1]));
            expect("r", S, new Rev(r), "HIDDEN", hint("hidden revision '" + r + "' " + h[2]));
            expect("r", B, new Rev(r), "OK", null);
        }
        for (int r : new int[] {18, 22}) {
            expect("r", V, new Rev(r), "HIDDEN", hint("hidden revision '" + r + "' is pruned"));
            expect("r", S, new Rev(r), "OK", null);
            expect("r", B, new Rev(r), "OK", null);
        }
        for (HgScope sc : S18Support.ALL) {
            expect("r", sc, new Rev(14), "OK", null);
            expect("r", sc, new Rev(40), "UNKNOWN", null);
        }
    }

    @Test
    void rt7FullNodes() throws Exception {
        try (Hg all = hg("r", B)) {
            NodeId n2 = S18Support.node(all, 2);
            NodeId n17 = S18Support.node(all, 17);
            NodeId n18 = S18Support.node(all, 18);
            NodeId n22 = S18Support.node(all, 22);
            expect("r", V, new Node(n2), "HIDDEN", hint("hidden revision '" + n2.toHex() + "' was rewritten as: 10e61f881bf7"));
            expect("r", S, new Node(n2), "HIDDEN", null);
            expect("r", B, new Node(n2), "OK", null);
            expect("r", V, new Node(n17), "HIDDEN", hint("hidden revision '" + n17.toHex() + "' is pruned"));
            expect("r", S, new Node(n17), "HIDDEN", hint("hidden revision '" + n17.toHex() + "' was rewritten as: 20224ad996d7"));
            expect("r", B, new Node(n17), "OK", null);
            for (NodeId n : new NodeId[] {n18, n22}) {
                expect("r", V, new Node(n), "UNKNOWN", null);
                expect("r", S, new Node(n), "OK", null);
                expect("r", B, new Node(n), "OK", null);
                expect("r", V, new Any(n.toHex()), "UNKNOWN", null);
            }
        }
    }

    @Test
    void rt8Prefixes() throws Exception {
        expect("r", V, new HexPrefix("28e2"), "HIDDEN", hint("hidden revision '28e2' was rewritten as: 10e61f881bf7"));
        expect("r", S, new HexPrefix("28e2"), "HIDDEN", null);
        expectRev("r", B, new HexPrefix("28e2"), 2);
        expect("r", V, new HexPrefix("cde"), "HIDDEN", null);
        expect("r", S, new HexPrefix("cde"), "HIDDEN", null);
        expectRev("r", B, new HexPrefix("cde"), 25);
        expect("r", V, new Any("28e2cf9"), "HIDDEN", hint("hidden revision '28e2cf9' was rewritten as: 10e61f881bf7"));
        expect("r", V, new Any("x20"), "UNKNOWN", null);
        expectRev("r", S, new Any("x20"), 18);
        expectRev("r", B, new Any("x20"), 18);
        expect("r", V, new Any("x22"), "UNKNOWN", null);
        expectRev("r", S, new Any("x22"), 22);
        expectRev("r", B, new Any("x22"), 22);
    }

    @Test
    void rt9AmbiguousPrefixes() throws Exception {
        for (HgScope sc : S18Support.ALL) {
            for (String p : new String[] {"f", "ed", "61"}) {
                expect("r", sc, new HexPrefix(p), "AMBIGUOUS", "ambiguous revision identifier: " + p);
            }
        }
    }

    @Test
    void rt10NumberBeforePrefix() throws Exception {
        expect("r", V, new Any("2"), "HIDDEN", null);
        expect("r", S, new Any("2"), "HIDDEN", null);
        expectRev("r", B, new Any("2"), 2);
        for (HgScope sc : S18Support.ALL) {
            expect("r", sc, new HexPrefix("2"), "AMBIGUOUS", null);
        }
    }

    @Test
    void rt11Names() throws Exception {
        expect("r", V, new Name("oldc1"), "UNKNOWN", null);
        expect("r", S, new Name("oldc1"), "UNKNOWN", null);
        expectRev("r", B, new Name("oldc1"), 2);
        for (HgScope sc : S18Support.ALL) {
            expectRev("r", sc, new Name("pinned"), 20);
            expectRev("r", sc, new Name("default"), 32);
            expect("r3", sc, new Name("hb"), "UNKNOWN", null);
        }
        expect("r3", V, new Name("ht"), "UNKNOWN", null);
        expect("r3", S, new Name("ht"), "UNKNOWN", null);
        expectRev("r3", B, new Name("ht"), 1);
    }

    @Test
    void rt11LocalTagPinsHidden() throws Exception {
        Path tmp = S18Support.copy("r");
        try {
            NodeId n2;
            try (Hg all = S18Support.open(tmp, "r", B)) {
                n2 = S18Support.node(all, 2);
            }
            Files.writeString(tmp.resolve("r/.hg/localtags"), n2.toHex() + " loc\n");
            for (HgScope sc : S18Support.ALL) {
                try (Hg h = S18Support.open(tmp, "r", sc)) {
                    assertThat(h.resolve().setSelector(new Rev(2)).call()).isEqualTo(n2);
                    assertThat(h.resolve().setSelector(new Name("loc")).call()).isEqualTo(n2);
                }
            }
        } finally {
            S18Support.delete(tmp);
        }
    }

    @Test
    void rt12Tip() throws Exception {
        for (HgScope sc : S18Support.ALL) {
            try (Hg h = hg("r", sc)) {
                assertThat(h.tip().call()).isEqualTo(S18Support.node(h.includingSecretAndHidden(), 32));
            }
        }
        for (HgScope sc : new HgScope[] {V, S}) {
            try (Hg h = hg("r2", sc)) {
                assertThat(h.tip().call()).isEqualTo(S18Support.node(h.includingSecretAndHidden(), 32));
            }
        }
        try (Hg h = hg("r2", B)) {
            assertThat(h.tip().call()).isEqualTo(S18Support.node(h, 33));
            assertThat(h.resolve().setSelector(new RevisionSelector.Tip()).call()).isEqualTo(S18Support.node(h, 33));
        }
    }

    @Test
    void rt13NegativeNumbers() throws Exception {
        for (HgScope sc : new HgScope[] {V, S}) {
            expect("r2", sc, new Rev(-1), "HIDDEN", hint("hidden revision '-1' is pruned"));
            expect("r2", sc, new Rev(33), "HIDDEN", hint("hidden revision '33' is pruned"));
            expectRev("r2", sc, new Rev(-2), 32);
        }
        expectRev("r2", B, new Rev(-1), 33);
        expectRev("r2", B, new Rev(-2), 32);
        expectRev("r2", B, new Rev(33), 33);
        for (HgScope sc : S18Support.ALL) {
            expect("r2", sc, new Rev(34), "UNKNOWN", null);
        }
    }

    @Test
    void rt15ChangesetsOrderAndFilter() throws Exception {
        try (Hg all = hg("r", B)) {
            NodeId n0 = S18Support.node(all, 0);
            NodeId n2 = S18Support.node(all, 2);
            NodeId n3 = S18Support.node(all, 3);
            NodeId n18 = S18Support.node(all, 18);
            NodeId missing = NodeId.fromHex("11".repeat(20));
            List<NodeId> req = List.of(n3, n2, n18, n0, NodeId.zero(), missing);
            String[] exp = {"3,0", "3,18,0", "3,2,18,0"};
            int i = 0;
            for (HgScope sc : S18Support.ALL) {
                try (Hg h = hg("r", sc)) {
                    List<NodeId> keys = new ArrayList<>(h.changesets().setNodes(req).call().keySet());
                    List<NodeId> want = new ArrayList<>();
                    for (String t : exp[i].split(",")) {
                        want.add(S18Support.node(all, Integer.parseInt(t)));
                    }
                    assertThat(keys).as(sc.toString()).isEqualTo(want);
                }
                i++;
            }
        }
    }

    @Test
    void rt26OrphanSecretChild() throws Exception {
        for (HgScope sc : S18Support.ALL) {
            expect("r5", sc, new Rev(33), "OK", null);
            expect("r5", sc, new Rev(35), "OK", null);
        }
    }

    @Test
    void rt27PublicWithMarker() throws Exception {
        for (HgScope sc : S18Support.ALL) {
            expect("r4", sc, new Rev(0), "OK", null);
        }
    }

    @Test
    void rt28SecretAndHiddenTable() throws Exception {
        try (Hg all = hg("r4", B)) {
            String[] s = new String[40];
            for (int r = 33; r <= 39; r++) {
                s[r] = S18Support.node(all, r).toShortHex(12);
            }
            // number rows: {revision, message in V, message in S}; a null message means the revision resolves
            Object[][] num = {
                {33, "was rewritten as: " + s[34], "was rewritten as: " + s[34]},
                {35, "is pruned", "was rewritten as: " + s[36]},
                {36, "is pruned", null},
                {37, "was rewritten as: " + s[39], "was rewritten as: " + s[39]},
                {38, "was rewritten as: " + s[39], "was rewritten as: " + s[39]},
                {34, null, null}, {39, null, null},
            };
            for (Object[] row : num) {
                int r = (Integer) row[0];
                NodeId n = S18Support.node(all, r);
                int ri = r;
                for (int k = 0; k < 2; k++) {
                    HgScope sc = k == 0 ? V : S;
                    String reason = (String) row[k + 1];
                    String kindNum = reason == null ? "OK" : "HIDDEN";
                    expect("r4", sc, new Rev(ri), kindNum, reason == null ? null : hint("hidden revision '" + ri + "' " + reason));
                    // full 40-character node: a secret revision that is not visible in V is UNKNOWN
                    String kind40 = reason == null ? "OK" : (k == 0 && (r == 33 || r == 36 || r == 38)) ? "UNKNOWN" : "HIDDEN";
                    expect("r4", sc, new Node(n), kind40, null);
                }
                expect("r4", B, new Rev(ri), "OK", null);
                expect("r4", B, new Node(n), "OK", null);
            }
            // secret revisions 33 and 38, hidden in S, are HIDDEN even by full node
            expect("r4", S, new Node(S18Support.node(all, 33)), "HIDDEN", null);
        }
    }

    @Test
    void rt29ArchivedAndInternal() throws Exception {
        for (String repo : new String[] {"r6", "r10"}) {
            expect(repo, V, new Rev(21), "HIDDEN", hint("hidden revision '21'"));
            expect(repo, S, new Rev(21), "HIDDEN", hint("hidden revision '21'"));
            expect(repo, B, new Rev(21), "OK", null);
            expect(repo, V, new Rev(23), "HIDDEN", hint("hidden revision '23' is pruned"));
            try (Hg all = hg(repo, B)) {
                expect(repo, V, new Node(S18Support.node(all, 23)), "UNKNOWN", null);
            }
            expect(repo, S, new Rev(23), "OK", null);
            expect(repo, B, new Rev(23), "OK", null);
        }
    }

    @Test
    void rt30WorkingParentPinsHidden() throws Exception {
        for (HgScope sc : S18Support.ALL) {
            expect("r2u", sc, new Rev(33), "OK", null);
        }
    }

    @Test
    void rt66ZeroNodeAndUnknownPrefix() throws Exception {
        for (HgScope sc : S18Support.ALL) {
            try (Hg h = hg("r", sc)) {
                assertThat(h.resolve().setSelector(new Node(NodeId.zero())).call()).isEqualTo(NodeId.zero());
                assertThat(h.resolve().setSelector(new RevisionSelector.NullRevision()).call()).isEqualTo(NodeId.zero());
            }
            expect("r", sc, new HexPrefix("fffffff0abcd"), "UNKNOWN", null);
        }
    }

    @Test
    void rt1xArchivedBranchAndTagVisibleNameKinds() throws Exception {
        // hb in r7 is a branch with only archived heads: unknown in V and S, resolvable only in B (HD-25)
        expect("r7", V, new Name("hb"), "UNKNOWN", null);
        expect("r7", S, new Name("hb"), "UNKNOWN", null);
        expectRev("r7", B, new Name("hb"), 33);
    }
}
