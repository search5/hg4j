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

import io.github.search5.hg4j.internal.query.Bookmarks;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.RepoState;
import io.github.search5.hg4j.internal.revlog.Revlog;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Predicate;

/**
 * The part of the repository that the server shows, the single {@code served} view: changesets in the secret, internal or
 * archived phase, and hidden changesets, do not exist for a remote client.
 *
 * <p>It bundles the repository state that one request sees and the helpers that decide visibility. Nothing is written to the
 * repository.
 *
 * @implNote A {@code batch} request builds a new instance after each write inside it, because the write changes what is
 *     visible. The set of excluded bookmark names is memoized per instance so that one request gives one answer for a name.
 */
final class Served {
    private static final HexFormat HEX = HexFormat.of();
    static final byte[] NULL = new byte[20];

    /** The open repository. */
    /** Whether evolution exchange is on: {@code listkeys} knows {@code obsolete} and {@code getbundle} may send markers. */
    boolean evolution;
    final OpenRepo repo;
    /** The repository state snapshot of this request. */
    final RepoState st;
    /** The changelog. */
    final Revlog cl;
    private final Predicate<String> bookmarkExcluded;
    private final java.util.Map<String, Boolean> excludedNames = new java.util.HashMap<>();

    /**
     * Creates the view.
     *
     * @param repo the open repository
     * @param bookmarkExcluded tells which bookmark names are excluded from exchange
     * @throws IOException if the repository state cannot be read
     */
    Served(OpenRepo repo, Predicate<String> bookmarkExcluded) throws IOException {
        this.repo = repo;
        this.st = RepoState.of(repo);
        this.cl = st.revlog();
        this.bookmarkExcluded = bookmarkExcluded;
    }

    /** Tells whether the revision is visible to a remote client (not secret, internal, archived or hidden). */
    boolean visible(int rev) {
        return st.isServed(rev);
    }

    /** Returns the revision number of {@code node}, or {@code -1} when the repository does not have it; visibility is not checked. */
    int find(byte[] node) {
        return cl.find(node);
    }

    /** Returns the revision number of a visible node, or {@code -1} when it is missing or not visible. */
    int visibleRev(byte[] node) {
        int r = cl.find(node);
        return r >= 0 && visible(r) ? r : -1;
    }

    /** Tells whether {@code node} is the null node (twenty zero bytes). */
    boolean isNull(byte[] node) {
        return java.util.Arrays.equals(node, NULL);
    }

    /** Returns the visible heads, highest revision number first. A revision is a head when no visible revision has it as a parent. */
    List<Integer> heads() {
        int n = cl.count();
        boolean[] hasChild = new boolean[n];
        for (int r = 0; r < n; r++) {
            if (visible(r)) {
                int a = cl.p1(r);
                int b = cl.p2(r);
                if (a >= 0) {
                    hasChild[a] = true;
                }
                if (b >= 0) {
                    hasChild[b] = true;
                }
            }
        }
        List<Integer> out = new ArrayList<>();
        for (int r = n - 1; r >= 0; r--) {
            if (visible(r) && !hasChild[r]) {
                out.add(r);
            }
        }
        return out;
    }

    /** Tells whether a bookmark name is excluded from exchange: true when the whole name, or the base of a divergent name, is excluded. */
    boolean excluded(String name) {
        // one request gives the same answer for the same name
        return excludedNames.computeIfAbsent(name,
                n -> io.github.search5.hg4j.internal.write.BookmarkWriter.excluded(bookmarkExcluded, n));
    }

    /**
     * Returns the bookmarks that go out in an exchange, in byte order of the name.
     *
     * <p>A bookmark goes out when it points to a visible changeset or to the null node (a null bookmark goes out even if every
     * changeset is secret), is not a divergent name (a name that contains {@code @} but does not end with it), and is not
     * excluded.
     *
     * @apiNote This matches Mercurial 7.2, whose {@code listkeys} also does not list divergent names.
     */
    List<Bookmarks.Entry> exchangedBookmarks() {
        List<Bookmarks.Entry> out = new ArrayList<>();
        for (Bookmarks.Entry b : st.bookmarks()) {
            int r = cl.find(b.node());
            if ((r >= 0 && visible(r) || java.util.Arrays.equals(b.node(), new byte[20])) && !io.github.search5.hg4j.internal.write.BookmarkWriter.divergent(b.name()) && !excluded(new String(b.name(), StandardCharsets.UTF_8))) {
                out.add(b);
            }
        }
        out.sort((x, y) -> java.util.Arrays.compareUnsigned(x.name(), y.name()));
        return out;
    }

    /** Returns the lower-case hexadecimal text of a node. */
    static String hex(byte[] node) {
        return HEX.formatHex(node);
    }

    /** Parses 40 hexadecimal characters (either case) into a node; anything else throws {@link BadRequest}. */
    static byte[] node(byte[] text) {
        if (text.length != 40) {
            throw new BadRequest("not a node");
        }
        try {
            return HEX.parseHex(new String(text, StandardCharsets.ISO_8859_1));
        } catch (IllegalArgumentException e) {
            throw new BadRequest("not a node");
        }
    }

    /** Parses a list of nodes separated by single spaces. Empty text gives an empty list; consecutive or surrounding spaces and short nodes throw {@link BadRequest}. */
    static List<byte[]> nodes(byte[] text) {
        List<byte[]> out = new ArrayList<>();
        if (text.length == 0) {
            return out;
        }
        int start = 0;
        for (int i = 0; i <= text.length; i++) {
            if (i == text.length || text[i] == ' ') {
                out.add(node(java.util.Arrays.copyOfRange(text, start, i)));
                start = i + 1;
            }
        }
        return out;
    }

    /** Encodes text as ISO-8859-1 bytes. */
    static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }
}
