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
package io.github.search5.hg4j.internal.wire;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.exchange.UrlQuote;
import io.github.search5.hg4j.internal.query.BranchCache;
import io.github.search5.hg4j.internal.query.Query;
import io.github.search5.hg4j.internal.query.QueryException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeMap;

/**
 * The discovery commands: {@code heads}, {@code branchmap}, {@code lookup}, {@code known}, {@code between}, {@code branches}.
 * All of them answer only from the part of the repository that the server shows ({@link Served}).
 *
 * @implNote Each method returns the response text bytes. Malformed input throws {@link BadRequest}; a refusal with text throws
 *     {@link Refusal}.
 */
final class SearchCommands {
    private SearchCommands() {}

    /**
     * Returns the visible heads on one line.
     *
     * @param refuseForLargefiles {@code true} for a repository with largefiles enabled: the plain {@code heads} command is
     *     refused with a text that tells the client to enable the extension (a largefiles client uses {@code lheads})
     * @throws Refusal as described above
     */
    static byte[] heads(Served s, boolean refuseForLargefiles) throws IOException {
        if (refuseForLargefiles) {
            throw new Refusal("\nThis repository uses the largefiles extension.\n\nPlease enable it in your Mercurial config file.\n");
        }
        return lheads(s);
    }

    /** Returns the heads for the {@code lheads} command, in the same format as {@code heads}. */
    static byte[] lheads(Served s) throws IOException {
        return formatHeads(BranchCache.compute(s.st));
    }

    /** Formats the visible heads on one line, highest revision first, separated by spaces; an empty repository gives the null node (forty zeros). */
    static byte[] formatHeads(BranchCache.Data d) {
        if (d.count() == 0) {
            return Served.ascii("0".repeat(40) + "\n");
        }
        StringBuilder sb = new StringBuilder();
        for (BranchCache.Head h : d.heads()) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(Served.hex(h.node()));
        }
        return Served.ascii(sb.append('\n').toString());
    }

    /** Returns the {@code branchmap}: one line per branch in byte order of the name, with the URL-quoted name followed by its heads in ascending revision order (closed heads included). */
    static byte[] branchmap(Served s) throws IOException {
        return formatBranchmap(BranchCache.compute(s.st));
    }

    /** Formats a branch cache as the {@code branchmap} text. */
    static byte[] formatBranchmap(BranchCache.Data d) {
        StringBuilder sb = new StringBuilder();
        for (BranchCache.Branch b : d.branches()) { // stored in byte order of the name
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(new String(UrlQuote.quote(b.name()), StandardCharsets.ISO_8859_1));
            for (BranchCache.Head h : b.heads()) { // ascending revision number
                sb.append(' ').append(Served.hex(h.node()));
            }
        }
        return Served.ascii(sb.toString());
    }

    /**
     * Resolves a name for the {@code lookup} command. The answer is {@code 1 <node>} on success and {@code 0 <message>} on
     * failure; the key is echoed back with exactly the bytes that were sent.
     *
     * @apiNote Failures use the texts of Mercurial 7.2: an ambiguous prefix gives {@code 00changelog@<key>: ambiguous identifier}
     *     (without a leading {@code x} of the key), a changeset outside the served subset gives
     *     {@code filtered revision '<key>' (not in 'served' subset)}, and anything else {@code unknown revision '<key>'}. A
     *     secret changeset addressed by number or hexadecimal prefix is reported as unknown, so its existence is not revealed.
     *     An empty key is answered as ambiguous.
     * @implNote The bookmark filter hides excluded bookmarks. The key is resolved with the same byte handling as stored names,
     *     so a name that is not UTF-8 can still be found by its bytes.
     */
    static byte[] lookup(Served s, byte[] key) throws IOException {
        Query q = Query.of(s.st, io.github.search5.hg4j.HgScope.VISIBLE).withBookmarkFilter(s::excluded);
        String spec = q.text(key); // decoded like stored names, so non-UTF-8 names are found by bytes
        if (key.length == 0) {
            return Served.ascii("0 00changelog@: ambiguous identifier\n");
        }
        try {
            Query.Resolved r = q.resolve(spec);
            return Served.ascii("1 " + Served.hex(r.node()) + "\n");
        } catch (QueryException e) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.writeBytes(Served.ascii("0 "));
            if (e.kind() == HgErrorKind.AMBIGUOUS) {
                // ambiguity only comes from prefixes; Mercurial shows the prefix without a leading 'x'
                return ambiguous(key[0] == 'x' ? Arrays.copyOfRange(key, 1, key.length) : key);
            } else if (e.kind() == HgErrorKind.HIDDEN && !secretHit(s, spec)) {
                out.writeBytes(Served.ascii("filtered revision '"));
                out.writeBytes(key);
                out.writeBytes(Served.ascii("' (not in 'served' subset)"));
            } else {
                out.writeBytes(Served.ascii("unknown revision '"));
                out.writeBytes(key);
                out.writeBytes(Served.ascii("'"));
            }
            out.write('\n');
            return out.toByteArray();
        }
    }

    /** Builds the {@code lookup} answer for an ambiguous identifier. */
    private static byte[] ambiguous(byte[] key) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(Served.ascii("0 00changelog@"));
        out.writeBytes(key);
        out.writeBytes(Served.ascii(": ambiguous identifier\n"));
        return out.toByteArray();
    }

    /** Tells whether the revision addressed by number, or by hexadecimal prefix, is secret in the default view; such a hit is reported as {@code unknown} so its existence is not revealed. */
    private static boolean secretHit(Served s, String spec) {
        try {
            long n = Long.parseLong(spec);
            int count = s.cl.count();
            long r = n >= 0 ? n : count + n;
            return r >= 0 && r < count && s.st.phases()[(int) r] >= 2;
        } catch (NumberFormatException e) {
            // not a number, so a hexadecimal name
        }
        String hex = spec.startsWith("x") ? spec.substring(1) : spec;
        if (hex.length() <= 40 && hex.chars().allMatch(c -> Character.digit(c, 16) >= 0)) {
            for (int r : s.cl.findByPrefix(hex.toLowerCase(java.util.Locale.ROOT))) {
                if (s.st.phases()[r] >= 2) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Answers {@code known}: one character per node, {@code 1} for a visible node or the null node, {@code 0} otherwise. */
    static byte[] known(Served s, byte[] nodes) {
        StringBuilder sb = new StringBuilder();
        for (byte[] n : Served.nodes(nodes)) {
            sb.append(s.isNull(n) || s.visibleRev(n) >= 0 ? '1' : '0');
        }
        return Served.ascii(sb.toString());
    }

    /**
     * Answers {@code between} for pairs {@code <top>-<bottom>} separated by spaces.
     *
     * <p>For each pair the first-parent chain from {@code top} down to (not including) {@code bottom}, or to the root, is walked,
     * and the nodes at distances 1, 2, 4, 8, ... from {@code top} are listed on one line.
     *
     * @throws BadRequest for empty input, a malformed pair, or an unknown {@code top}
     * @implNote The chain is collected in a list first, so the memory use is proportional to the chain length.
     */
    static byte[] between(Served s, byte[] pairs) {
        if (pairs.length == 0) {
            throw new BadRequest("empty pairs");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int start = 0;
        for (int i = 0; i <= pairs.length; i++) {
            if (i < pairs.length && pairs[i] != ' ') {
                continue;
            }
            byte[] pair = Arrays.copyOfRange(pairs, start, i);
            start = i + 1;
            if (pair.length != 81 || pair[40] != '-') {
                throw new BadRequest("bad pair");
            }
            byte[] top = Served.node(Arrays.copyOfRange(pair, 0, 40));
            byte[] bottom = Served.node(Arrays.copyOfRange(pair, 41, 81));
            int n = s.isNull(top) ? -1 : s.visibleRev(top);
            if (n < 0 && !s.isNull(top)) {
                throw new BadRequest("unknown top");
            }
            int bottomRev = s.isNull(bottom) ? -1 : s.find(bottom);
            // collect the chain along first parents down to just before bottom (or the root), then pick distances 1, 2, 4, ...
            List<Integer> chain = new ArrayList<>();
            for (int walk = n; walk >= 0 && walk != bottomRev; walk = s.cl.p1(walk)) {
                chain.add(walk);
            }
            List<String> picked = new ArrayList<>();
            for (int distance = 1; distance < chain.size(); distance *= 2) {
                picked.add(Served.hex(s.cl.node(chain.get(distance))));
            }
            out.writeBytes(Served.ascii(String.join(" ", picked) + "\n"));
        }
        return out.toByteArray();
    }

    /**
     * Answers {@code branches}: for each given node (the tip when none is given) one line {@code <node> <base> <p1> <p2>}, where
     * {@code base} is found by following the single parent while the revision has exactly one parent, so it is the first root or
     * merge of the linear stretch.
     *
     * @throws BadRequest for an unknown node
     */
    static byte[] branches(Served s, byte[] nodes) {
        List<Integer> revs = new ArrayList<>();
        List<byte[]> given = Served.nodes(nodes);
        if (given.isEmpty()) {
            revs.add(s.st.servedTip());
        }
        for (byte[] n : given) {
            if (s.isNull(n)) {
                revs.add(-1);
            } else {
                int r = s.visibleRev(n);
                if (r < 0) {
                    throw new BadRequest("unknown node");
                }
                revs.add(r);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (int r : revs) {
            int a = r;
            while (a >= 0 && parents(s, a) == 1) {
                a = s.cl.p1(a) >= 0 ? s.cl.p1(a) : s.cl.p2(a);
            }
            sb.append(r < 0 ? "0".repeat(40) : Served.hex(s.cl.node(r))).append(' ');
            sb.append(nodeOrZero(s, a)).append(' ');
            sb.append(a < 0 ? "0".repeat(40) : nodeOrZero(s, s.cl.p1(a))).append(' ');
            sb.append(a < 0 ? "0".repeat(40) : nodeOrZero(s, s.cl.p2(a))).append('\n');
        }
        return Served.ascii(sb.toString());
    }

    /** Returns the number of parents of a revision. */
    private static int parents(Served s, int r) {
        return (s.cl.p1(r) >= 0 ? 1 : 0) + (s.cl.p2(r) >= 0 ? 1 : 0);
    }

    /** Returns the hexadecimal node of a revision, or forty zeros for a negative number. */
    private static String nodeOrZero(Served s, int r) {
        return r < 0 ? "0".repeat(40) : Served.hex(s.cl.node(r));
    }
}
