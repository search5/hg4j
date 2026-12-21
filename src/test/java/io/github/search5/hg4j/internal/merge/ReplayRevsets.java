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
package io.github.search5.hg4j.internal.merge;

import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.Query;
import io.github.search5.hg4j.internal.query.QueryException;
import io.github.search5.hg4j.internal.query.RepoState;
import io.github.search5.hg4j.internal.revlog.Revlog;
import java.io.IOException;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * For S13 golden replay only: resolves the golden graft arguments (revset expressions from the hg command line) into the 40-character nodes the library accepts. The library itself does not
 * accept revset expressions (S11 D-1). The expressions this test tool understands are only those that appear in the golden scenes: a name, {@code a+b}, {@code a:b}, {@code a::b} and
 * {@code none()}. Name resolution reuses the library's S11 resolution ({@link Query#resolve}) unchanged.
 */
final class ReplayRevsets {
    private static final HexFormat HEX = HexFormat.of();

    private ReplayRevsets() {}

    /** An expression of an unknown shape, or a name that does not resolve, gives a {@link QueryException} (hg aborts). */
    static List<String> eval(OpenRepo repo, String expr) throws IOException {
        RepoState st = RepoState.of(repo);
        Query q = Query.of(st, io.github.search5.hg4j.HgScope.INCLUDING_SECRET);
        Revlog cl = st.revlog();
        Set<Integer> out = new LinkedHashSet<>();
        for (String term : expr.split("\\+", -1)) {
            out.addAll(term(q, cl, term.trim()));
        }
        List<String> hexes = new ArrayList<>();
        for (int r : out) {
            hexes.add(HEX.formatHex(cl.node(r)));
        }
        return hexes;
    }

    /** One name to a 40-character node (the graft destination and base); the null node gives 40 zeros. */
    static String one(OpenRepo repo, String name) throws IOException {
        RepoState st = RepoState.of(repo);
        Query.Resolved r = Query.of(st, io.github.search5.hg4j.HgScope.INCLUDING_SECRET).resolve(name);
        return HEX.formatHex(r.node());
    }

    private static List<Integer> term(Query q, Revlog cl, String t) throws IOException {
        if (t.equals("none()")) {
            return List.of();
        }
        int dag = t.indexOf("::");
        if (dag >= 0) {
            int a = rev(q, t.substring(0, dag));
            int b = rev(q, t.substring(dag + 2));
            BitSet anc = Query.ancestors(cl, b);
            List<Integer> r = new ArrayList<>();
            for (int i = 0; i < cl.count(); i++) {
                if (anc.get(i) && Query.ancestors(cl, i).get(a)) {
                    r.add(i);
                }
            }
            return r;
        }
        int colon = t.indexOf(':');
        if (colon >= 0) {
            int a = rev(q, t.substring(0, colon));
            int b = rev(q, t.substring(colon + 1));
            List<Integer> r = new ArrayList<>();
            for (int i = a; a <= b ? i <= b : i >= b; i += a <= b ? 1 : -1) {
                r.add(i);
            }
            return r;
        }
        return List.of(rev(q, t));
    }

    private static int rev(Query q, String name) throws IOException {
        Query.Resolved r = q.resolve(name);
        if (r.rev() < 0) {
            throw new QueryException(io.github.search5.hg4j.errors.HgErrorKind.UNKNOWN, "null is not a source: " + name);
        }
        return r.rev();
    }
}
