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

import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.internal.config.ConfigValues;
import io.github.search5.hg4j.internal.config.EffectiveConfig;
import io.github.search5.hg4j.internal.error.RepoFormatException;

/**
 * Repository settings that a merge reads: copy tracing and the choice of the merge base.
 *
 * @apiNote Merge-tool settings are not read.
 */
public final class MergeSettings {
    private MergeSettings() {}

    /**
     * Decides whether copy and rename tracing is on.
     *
     * @param cfg effective configuration
     * @return {@code false} when {@code merge.followcopies} (default true) is false or {@code experimental.copytrace} is a
     *     boolean false value; {@code true} otherwise
     * @throws HgRepositoryException when a configuration value cannot be read
     * @apiNote A non-boolean {@code experimental.copytrace} leaves tracing on, as observed in Mercurial 7.2.
     */
    public static boolean followCopies(EffectiveConfig cfg) throws HgRepositoryException {
        if (!cfg.getBoolean("merge", "followcopies", true)) {
            return false;
        }
        String ct = cfg.get("experimental", "copytrace");
        if (ct == null) {
            return true;
        }
        try {
            return ConfigValues.parseBool("experimental", "copytrace", ct);
        } catch (RepoFormatException e) {
            return true; // non-boolean text leaves tracing on
        }
    }

    /**
     * Selects the merge base(s) for two heads.
     *
     * <p>With several lowest common ancestors and a {@code merge.preferancestor} that is not exactly one {@code *}, a single
     * base is used: the first listed item that is a lowest common ancestor, otherwise the one with the smallest changeset
     * node. Items are 40-digit nodes, node prefixes, revision numbers (negative counts from the end), bookmarks or tag
     * names; revsets are not evaluated.
     *
     * @param st repository state
     * @param cfg effective configuration
     * @param a first head revision
     * @param c second head revision
     * @return the base revisions: all lowest common ancestors, or the single chosen one
     * @throws HgRepositoryException when reading the history or configuration fails
     * @throws MergeModel.Refused ({@code CONFIG}) when an item that is reached is an ambiguous identifier
     * @apiNote An ambiguous item aborts the merge, as observed in Mercurial 7.2 and its Rust extension; items after the first
     *     matching one are not examined.
     */
    public static java.util.List<Integer> selectBases(io.github.search5.hg4j.internal.query.RepoState st, EffectiveConfig cfg, int a, int c)
            throws HgRepositoryException {
        io.github.search5.hg4j.internal.revlog.Revlog cl = st.revlog();
        java.util.List<Integer> lcas = TreeMerge.lowestCommonAncestors(cl, a, c);
        if (lcas.size() <= 1) {
            return lcas;
        }
        String pref = cfg.get("merge", "preferancestor");
        java.util.List<String> items = new java.util.ArrayList<>();
        if (pref != null) {
            items.addAll(splitItems(pref));
        } else {
            items.add("*");
        }
        if (items.size() == 1 && items.get(0).equals("*")) {
            return lcas;
        }
        for (String it : items) {
            if (it.equals("*") || it.equals("null")) {
                continue;
            }
            int r = resolve(st, it);
            if (r == AMBIGUOUS) {
                throw new MergeModel.Refused(io.github.search5.hg4j.errors.HgErrorKind.CONFIG,
                        "merge.preferancestor: ambiguous identifier '" + it + "'");
            }
            if (r >= 0 && lcas.contains(r)) {
                return java.util.List.of(r);
            }
        }
        int best = lcas.get(0);
        for (int r : lcas) {
            if (java.util.Arrays.compareUnsigned(cl.node(r), cl.node(best)) < 0) {
                best = r;
            }
        }
        return java.util.List.of(best);
    }

    /**
     * Splits a setting value into items on whitespace or commas.
     *
     * @implNote A double-quoted item is one item with the quotes removed and may contain spaces; an unclosed quote is not
     *     interpreted and stays part of the name; single quotes are ordinary characters (observed Mercurial behavior).
     */
    static java.util.List<String> splitItems(String value) {
        java.util.List<String> out = new java.util.ArrayList<>();
        int n = value.length();
        int i = 0;
        while (i < n) {
            char ch = value.charAt(i);
            if (ch == ',' || Character.isWhitespace(ch)) {
                i++;
                continue;
            }
            if (ch == '"') {
                int close = value.indexOf('"', i + 1);
                if (close >= 0) {
                    out.add(value.substring(i + 1, close));
                    i = close + 1;
                    continue;
                }
            }
            int j = i;
            while (j < n && value.charAt(j) != ',' && !Character.isWhitespace(value.charAt(j))) {
                j++;
            }
            out.add(value.substring(i, j));
            i = j;
        }
        return out;
    }

    private static final int AMBIGUOUS = -2;

    /**
     * Resolves one item to a revision: {@code -1} when nothing matches, {@link #AMBIGUOUS} when a prefix is ambiguous.
     *
     * <p>Lookup order: 40-digit node, revision number, bookmark, tag, hex prefix. {@code tip} and {@code .} resolve to nothing.
     *
     * @implNote A hex prefix may start with one lowercase {@code x} (which separates an all-digit prefix from a revision
     *     number), is case-insensitive, and an empty prefix matches every revision. The null node (40 zeros) and the working
     *     directory node (40 f) are phantom candidates, so {@code f} is ambiguous even when exactly one revision starts with
     *     {@code f}. Observed in Mercurial 7.2: {@code x0} is ambiguous when a node starts with {@code 0}, while {@code 00}
     *     and {@code ff} are not, because each matches only one phantom. Tags (global and local) are consulted after
     *     bookmarks, which win on the same name; secret changesets are not hidden.
     */
    private static int resolve(io.github.search5.hg4j.internal.query.RepoState st, String name) {
        io.github.search5.hg4j.internal.revlog.Revlog cl = st.revlog();
        if (name.matches("[0-9a-fA-F]{40}")) {
            return cl.find(java.util.HexFormat.of().parseHex(name.toLowerCase(java.util.Locale.ROOT)));
        }
        if (name.matches("0|-?[1-9][0-9]{0,17}")) {
            long n = Long.parseLong(name);
            long r = n < 0 ? cl.count() + n : n;
            if (r >= 0 && r < cl.count()) {
                return (int) r;
            }
            // out of range: continue with names and hex prefixes
        }
        if (name.equals("tip") || name.equals(".")) {
            // A tag of the same name is not consulted: tip cannot be a common ancestor of two heads, and a server has no working copy for '.'.
            return -1;
        }
        for (io.github.search5.hg4j.internal.query.Bookmarks.Entry e : st.bookmarks()) {
            if (new String(e.name(), java.nio.charset.StandardCharsets.UTF_8).equals(name)) {
                return cl.find(e.node());
            }
        }
        // tags (.hgtags and localtags): after bookmarks, before hex prefixes
        try {
            for (io.github.search5.hg4j.internal.query.Query.TagEntry t : io.github.search5.hg4j.internal.query.Query.of(st, io.github.search5.hg4j.HgScope.INCLUDING_SECRET).tags()) {
                if (t.name().equals(name)) {
                    return cl.find(t.node());
                }
            }
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        String hexPart = name.startsWith("x") ? name.substring(1) : name;
        if (hexPart.matches("[0-9a-fA-F]{0,39}") || hexPart.length() == 40 && name.startsWith("x") && hexPart.matches("[0-9a-fA-F]{40}")) {
            String p = hexPart.toLowerCase(java.util.Locale.ROOT);
            int[] m = cl.findByPrefix(p);
            boolean zeros = p.chars().allMatch(ch -> ch == '0');
            boolean effs = p.chars().allMatch(ch -> ch == 'f');
            int phantoms = p.isEmpty() ? 2 : (zeros ? 1 : 0) + (effs ? 1 : 0);
            if (m.length + phantoms > 1) {
                return AMBIGUOUS;
            }
            return m.length == 1 ? m[0] : -1;
        }
        return -1;
    }
}
