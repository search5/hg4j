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
package io.github.search5.hg4j.internal.remote;

import io.github.search5.hg4j.errors.HgErrorKind;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Client side of the discovery, key, and name-resolution wire commands ({@code heads}, {@code known}, {@code listkeys},
 * {@code lookup}, {@code branchmap}, {@code branches}, {@code between}, and {@code batch}).
 *
 * <p>Answers are read only up to {@code max} bytes; a longer answer fails with {@code LIMIT_EXCEEDED} from the {@link Peer}. A
 * malformed answer raises a {@link RemoteException} of kind {@code PROTOCOL}.
 *
 * @implNote Text is exchanged as ISO-8859-1, so one char is one byte; names are converted with {@link #bytesText}. Instances
 *     are not thread-safe. When the remote advertises {@code batch}, discovery and name lookups are sent as one request.
 */
final class WireClient {
    static final String NULL_HEX = "0".repeat(40);
    private static final HexFormat HEX = HexFormat.of();

    final Peer peer;
    private final long max;
    private String headsCommand = "heads";

    WireClient(Peer peer, long max) {
        this.peer = peer;
        this.max = max;
    }

    static String hex(byte[] node) {
        return HEX.formatHex(node);
    }

    static byte[] latin(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    /** Converts a name to text in which each char is one byte of its UTF-8 encoding. */
    static String bytesText(String name) {
        return new String(name.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
    }

    static Map<String, byte[]> args(String... kv) {
        Map<String, byte[]> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1].getBytes(StandardCharsets.ISO_8859_1));
        }
        return m;
    }

    static String joinHex(List<byte[]> nodes) {
        StringBuilder sb = new StringBuilder();
        for (byte[] n : nodes) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(hex(n));
        }
        return sb.toString();
    }

    static List<byte[]> parseNodes(String line) throws RemoteException {
        List<byte[]> out = new ArrayList<>();
        for (String w : line.strip().split(" +")) {
            if (w.isEmpty()) {
                continue;
            }
            out.add(parseNode(w));
        }
        return out;
    }

    static byte[] parseNode(String w) throws RemoteException {
        if (w.length() != 40) {
            throw new RemoteException(HgErrorKind.PROTOCOL, "the remote sent a malformed node");
        }
        try {
            return HEX.parseHex(w);
        } catch (IllegalArgumentException e) {
            throw new RemoteException(HgErrorKind.PROTOCOL, "the remote sent a malformed node");
        }
    }

    /** Sets the command used to list heads; a remote that serves largefiles answers {@code lheads} instead of {@code heads}. */
    void headsCommand(String name) {
        this.headsCommand = name;
    }

    /** Returns the remote heads; empty for an empty repository. */
    List<byte[]> heads() throws IOException {
        return headsFrom(new String(peer.call(headsCommand, Map.of(), max), StandardCharsets.ISO_8859_1));
    }

    /**
     * Parses the answer of {@code heads}.
     *
     * @param text the raw answer
     * @return the heads; the null node is dropped
     * @throws RemoteException with kind {@code PROTOCOL} if a field is not 40 hexadecimal digits
     * @apiNote This reads the answer as Mercurial 7.2 does: the last character is removed whatever it is (even if it is not
     *     a newline); an empty remainder means no heads; otherwise the remainder is split at single spaces and each field must
     *     be 40 hexadecimal digits. Leading, trailing, or doubled spaces, CR, and tabs are format errors.
     */
    static List<byte[]> headsFrom(String text) throws RemoteException {
        List<byte[]> out = new ArrayList<>();
        String t = text.isEmpty() ? "" : text.substring(0, text.length() - 1);
        if (t.isEmpty()) {
            return out;
        }
        for (String w : t.split(" ", -1)) {
            byte[] n = parseNode(w);
            if (!Graph.isNull(n)) {
                out.add(n);
            }
        }
        return out;
    }

    /** Asks the remote which of the nodes it knows; returns an array parallel to {@code nodes}. */
    boolean[] known(List<byte[]> nodes) throws IOException {
        if (nodes.isEmpty()) {
            return new boolean[0];
        }
        byte[] r = peer.call("known", args("nodes", joinHex(nodes)), max);
        return knownFrom(new String(r, StandardCharsets.ISO_8859_1), nodes.size());
    }

    /** Parses the answer of {@code known}: one character, {@code 0} or {@code 1}, per queried node. Any other shape or length is rejected with {@code PROTOCOL}. */
    static boolean[] knownFrom(String text, int n) throws RemoteException {
        if (text.length() != n) {
            throw new RemoteException(HgErrorKind.PROTOCOL, "the remote answered known in a wrong form");
        }
        boolean[] out = new boolean[n];
        for (int i = 0; i < n; i++) {
            char c = text.charAt(i);
            if (c != '0' && c != '1') {
                throw new RemoteException(HgErrorKind.PROTOCOL, "the remote answered known in a wrong form");
            }
            out[i] = c == '1';
        }
        return out;
    }

    /** Result of {@link #headsAndKnown}: the remote heads and the {@code known} flags of the sample. */
    record HeadsKnown(List<byte[]> heads, boolean[] known) {}

    /** Asks for the heads and the {@code known} flags of {@code sample} in one {@code batch} request if advertised, otherwise in separate requests (all flags are false if {@code known} is not advertised). */
    HeadsKnown headsAndKnown(List<byte[]> sample) throws IOException {
        if (peer.has("batch")) {
            String cmds = headsCommand + " ;known nodes=" + escape(joinHex(sample));
            List<String> res = splitBatch(peer.call("batch", args("cmds", cmds), max));
            if (res.size() != 2) {
                throw new RemoteException(HgErrorKind.PROTOCOL, "the remote answered batch with a wrong count");
            }
            return new HeadsKnown(headsFrom(res.get(0)), knownFrom(res.get(1), sample.size()));
        }
        List<byte[]> h = heads();
        return new HeadsKnown(h, peer.has("known") ? known(sample) : new boolean[sample.size()]);
    }

    /** Result of {@link #bookmarksAndLookups}: the bookmark table and the node found for each looked-up key, in order. */
    record Names(Map<String, byte[]> bookmarks, List<byte[]> lookups) {}

    /**
     * Fetches {@code listkeys bookmarks} and {@code lookup} for each key, in one {@code batch} request if advertised, otherwise
     * separately.
     *
     * @param keys names to look up
     * @param wantBookmarks whether to fetch the bookmark table
     * @return the bookmarks and the nodes
     * @throws IOException on a transport failure; a key unknown to the remote fails with {@code UNKNOWN}
     */
    Names bookmarksAndLookups(List<String> keys, boolean wantBookmarks) throws IOException {
        List<byte[]> nodes = new ArrayList<>();
        Map<String, byte[]> marks = new LinkedHashMap<>();
        if (peer.has("batch") && keys.size() + (wantBookmarks ? 1 : 0) > 0) {
            StringBuilder cmds = new StringBuilder();
            if (wantBookmarks) {
                cmds.append("listkeys namespace=bookmarks");
            }
            for (String k : keys) {
                if (cmds.length() > 0) {
                    cmds.append(';');
                }
                cmds.append("lookup key=").append(escape(bytesText(k)));
            }
            List<String> res = splitBatch(peer.call("batch", args("cmds", cmds.toString()), max));
            int i = 0;
            if (wantBookmarks) {
                marks = parseBookmarkKeys(res.get(i++));
            }
            for (String ignored : keys) {
                nodes.add(parseLookup(res.get(i++)));
            }
            if (i != res.size()) {
                throw new RemoteException(HgErrorKind.PROTOCOL, "the remote answered batch with a wrong count");
            }
            return new Names(marks, nodes);
        }
        if (wantBookmarks) {
            marks = bookmarks();
        }
        for (String k : keys) {
            nodes.add(lookup(k));
        }
        return new Names(marks, nodes);
    }

    /** Resolves one name on the remote and returns its node; an unknown name fails with {@code UNKNOWN}. */
    byte[] lookup(String key) throws IOException {
        return parseLookup(new String(peer.call("lookup", args("key", bytesText(key)), max), StandardCharsets.ISO_8859_1));
    }

    /** Parses the answer of {@code lookup}: {@code 1 <40 hex digits>} plus a newline, or {@code 0 <remote error text>} plus a newline (kind {@code UNKNOWN}). Anything else is a {@code PROTOCOL} error. */
    private static byte[] parseLookup(String text) throws RemoteException {
        if (text.length() < 3 || !text.endsWith("\n") || text.charAt(1) != ' ' || text.charAt(0) != '0' && text.charAt(0) != '1') {
            throw new RemoteException(HgErrorKind.PROTOCOL, "the remote answered lookup in a wrong form");
        }
        String rest = text.substring(2, text.length() - 1);
        if (text.charAt(0) == '0') {
            throw new RemoteException(HgErrorKind.UNKNOWN, rest);
        }
        return parseNode(rest);
    }

    /** Fetches the remote bookmarks (name to node; an invalid node is an empty array). */
    Map<String, byte[]> bookmarks() throws IOException {
        return parseBookmarkKeys(new String(peer.call("listkeys", args("namespace", "bookmarks"), max), StandardCharsets.ISO_8859_1));
    }

    private static Map<String, byte[]> parseBookmarkKeys(String text) {
        Map<String, byte[]> out = new LinkedHashMap<>();
        for (String line : text.split("\n")) {
            int tab = line.indexOf('\t');
            if (tab < 0) {
                continue;
            }
            byte[] node = new byte[0]; // an invalid value is skipped later and reported
            if (line.length() - tab - 1 == 40) {
                try {
                    node = HEX.parseHex(line.substring(tab + 1));
                } catch (IllegalArgumentException e) {
                    node = new byte[0];
                }
            }
            // names should be UTF-8; otherwise they are decoded byte by byte, because U+FFFD would make different names equal
            out.put(io.github.search5.hg4j.internal.common.TextDecoding.decode(
                    line.substring(0, tab).getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.ISO_8859_1), node);
        }
        return out;
    }

    /** Result of {@code listkeys phases}: whether the remote is publishing and its draft roots. */
    record PhaseKeys(boolean publishing, List<byte[]> draftRoots) {}

    /** Fetches the remote phase roots; malformed lines are dropped. */
    PhaseKeys phaseKeys() throws IOException {
        String text = new String(peer.call("listkeys", args("namespace", "phases"), max), StandardCharsets.ISO_8859_1);
        boolean publishing = false;
        List<byte[]> roots = new ArrayList<>();
        for (String line : text.split("\n")) {
            int tab = line.indexOf('\t');
            if (tab <= 0) {
                continue;
            }
            String k = line.substring(0, tab);
            String v = line.substring(tab + 1);
            if (k.equals("publishing")) {
                publishing = v.equals("True");
            } else if (k.length() == 40 && !v.equals("0")) {
                try {
                    roots.add(HEX.parseHex(k));
                } catch (IllegalArgumentException e) {
                    // a malformed line is dropped
                }
            }
        }
        return new PhaseKeys(publishing, roots);
    }

    /** Fetches the remote branch map: branch name to its heads. */
    Map<String, List<byte[]>> branchmap() throws IOException {
        String text = new String(peer.call("branchmap", Map.of(), max), StandardCharsets.ISO_8859_1);
        Map<String, List<byte[]>> out = new LinkedHashMap<>();
        for (String line : text.split("\n")) {
            if (line.isEmpty()) {
                continue;
            }
            String[] w = line.split(" ");
            if (w.length == 0) {
                throw new RemoteException(HgErrorKind.PROTOCOL, "the remote answered branchmap in a wrong form");
            }
            List<byte[]> heads = new ArrayList<>();
            for (int i = 1; i < w.length; i++) {
                heads.add(parseNode(w[i]));
            }
            out.put(new String(unquote(w[0]), StandardCharsets.UTF_8), heads);
        }
        return out;
    }

    private static byte[] unquote(String s) {
        return io.github.search5.hg4j.internal.exchange.UrlQuote.unquote(s.getBytes(StandardCharsets.ISO_8859_1));
    }

    // ---- legacy discovery (branches, between) ----

    /** One line of {@code branches}: the node, its ancestor (the first revision that does not have exactly one parent), and the ancestor's two parents (the null node if absent). */
    record Branch(byte[] node, byte[] ancestor, byte[] p1, byte[] p2) {}

    /** Runs the legacy {@code branches} command; one {@link Branch} per node, else {@code PROTOCOL}. */
    List<Branch> branches(List<byte[]> nodes) throws IOException {
        String text = new String(peer.call("branches", args("nodes", joinHex(nodes)), max), StandardCharsets.ISO_8859_1);
        List<Branch> out = new ArrayList<>();
        for (String line : text.split("\n")) {
            if (line.isBlank()) {
                continue;
            }
            String[] w = line.strip().split(" ");
            if (w.length != 4) {
                throw new RemoteException(HgErrorKind.PROTOCOL, "the remote answered branches in a wrong form");
            }
            out.add(new Branch(parseNode(w[0]), parseNode(w[1]), parseNode(w[2]), parseNode(w[3])));
        }
        if (out.size() != nodes.size()) {
            throw new RemoteException(HgErrorKind.PROTOCOL, "the remote answered branches with a wrong count");
        }
        return out;
    }

    /** Runs the legacy {@code between} command; for each (top, bottom) pair it returns the nodes at distance 1, 2, 4, ... from the top along first parents. */
    List<List<byte[]>> between(List<byte[][]> pairs) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (byte[][] p : pairs) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(hex(p[0])).append('-').append(hex(p[1]));
        }
        String text = new String(peer.call("between", args("pairs", sb.toString()), max), StandardCharsets.ISO_8859_1);
        String[] lines = text.split("\n", -1);
        if (lines.length != pairs.size() + 1 || !lines[pairs.size()].isEmpty()) {
            throw new RemoteException(HgErrorKind.PROTOCOL, "the remote answered between in a wrong form");
        }
        List<List<byte[]>> out = new ArrayList<>();
        for (int i = 0; i < pairs.size(); i++) {
            out.add(parseNodes(lines[i]));
        }
        return out;
    }

    // ---- batch quoting ----

    /** Quotes a value for {@code batch}: {@code :} {@code ,} {@code ;} {@code =} become {@code :c} {@code :o} {@code :s} {@code :e}. */
    static String escape(String s) {
        return s.replace(":", ":c").replace(",", ":o").replace(";", ":s").replace("=", ":e");
    }

    /** Reverses {@link #escape}. */
    static String unescape(String s) {
        return s.replace(":e", "=").replace(":s", ";").replace(":o", ",").replace(":c", ":");
    }

    /** Splits a {@code batch} answer at {@code ;} and unquotes each result. */
    static List<String> splitBatch(byte[] body) {
        String text = new String(body, StandardCharsets.ISO_8859_1);
        List<String> out = new ArrayList<>();
        for (String part : text.split(";", -1)) {
            out.add(unescape(part));
        }
        return out;
    }

    static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            o.writeBytes(p);
        }
        return o.toByteArray();
    }
}
