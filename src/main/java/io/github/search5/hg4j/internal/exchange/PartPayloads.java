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
package io.github.search5.hg4j.internal.exchange;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Decoders and encoders for the payload formats of bundle2 parts: node lists, phase heads, bookmarks, listkeys lines, tags
 * filenodes and the revision-branch cache. Integers are big-endian.
 *
 * @implNote A payload whose fixed-size records are cut in the middle is a format error ({@link BundleException.Reason#FORMAT}),
 *     except the filenode list, which silently drops a tail shorter than 40 bytes. Memory is never reserved for a declared
 *     length; the branch-cache decoder checks the declared counts against the remaining bytes first.
 */
public final class PartPayloads {
    private static final int NODE = 20;

    private PartPayloads() {}

    /**
     * One phase and its head node.
     *
     * @param phase the phase number
     * @param node the head node id
     */
    public record PhaseHead(int phase, byte[] node) {}

    /**
     * One bookmark: a 20-byte node and a name. A node of twenty {@code 0xff} bytes means "must be absent" or "delete".
     *
     * @param node the node id
     * @param name the bookmark name bytes
     */
    public record BookmarkEntry(byte[] node, byte[] name) {}

    /**
     * The open and the closed head changesets of one branch.
     *
     * @param name the branch name bytes
     * @param open the open heads
     * @param closed the closed heads
     */
    public record BranchEntry(byte[] name, List<byte[]> open, List<byte[]> closed) {}

    /**
     * One {@code hgtagsfnodes} record.
     *
     * @param changeset the changeset node id
     * @param hgtags the filelog node of its {@code .hgtags}; twenty zero bytes when it has none
     */
    public record Fnode(byte[] changeset, byte[] hgtags) {}

    /**
     * One {@code listkeys} line.
     *
     * @param key the key bytes
     * @param value the value bytes
     */
    public record Key(byte[] key, byte[] value) {}

    private static BundleException bad(String what) {
        return new BundleException(BundleException.Reason.FORMAT, what);
    }

    /** Decodes a node list (repeated 20-byte ids); a length that is not a multiple of 20 is a format error. */
    public static List<byte[]> decodeNodes(byte[] payload) throws BundleException {
        if (payload.length % NODE != 0) {
            throw bad("bad node list");
        }
        List<byte[]> out = new ArrayList<>();
        for (int i = 0; i < payload.length; i += NODE) {
            out.add(Arrays.copyOfRange(payload, i, i + NODE));
        }
        return out;
    }

    /** Encodes a node list. */
    public static byte[] encodeNodes(List<byte[]> nodes) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(nodes.size() * NODE);
        for (byte[] n : nodes) {
            o.writeBytes(n);
        }
        return o.toByteArray();
    }

    /** Decodes a phase-heads list (repeated i32 phase and 20-byte node); a partial record is a format error. */
    public static List<PhaseHead> decodePhases(byte[] payload) throws BundleException {
        if (payload.length % (4 + NODE) != 0) {
            throw bad("bad phase-heads stream");
        }
        ByteBuffer b = ByteBuffer.wrap(payload);
        List<PhaseHead> out = new ArrayList<>();
        while (b.hasRemaining()) {
            int phase = b.getInt();
            byte[] n = new byte[NODE];
            b.get(n);
            out.add(new PhaseHead(phase, n));
        }
        return out;
    }

    /** Encodes a phase-heads list. */
    public static byte[] encodePhases(List<PhaseHead> heads) {
        ByteBuffer b = ByteBuffer.allocate(heads.size() * (4 + NODE));
        for (PhaseHead h : heads) {
            b.putInt(h.phase());
            b.put(h.node());
        }
        return b.array();
    }

    /** Decodes a bookmark list (repeated 20-byte node, u16 name length, name bytes); a truncated record is a format error. */
    public static List<BookmarkEntry> decodeBookmarks(byte[] payload) throws BundleException {
        ByteBuffer b = ByteBuffer.wrap(payload);
        List<BookmarkEntry> out = new ArrayList<>();
        while (b.hasRemaining()) {
            if (b.remaining() < NODE + 2) {
                throw bad("bad bookmark stream");
            }
            byte[] n = new byte[NODE];
            b.get(n);
            int len = b.getShort() & 0xffff;
            if (b.remaining() < len) {
                throw bad("bad bookmark stream");
            }
            byte[] name = new byte[len];
            b.get(name);
            out.add(new BookmarkEntry(n, name));
        }
        return out;
    }

    /**
     * Encodes a bookmark list.
     *
     * @throws IllegalArgumentException if a name is longer than 65535 bytes
     */
    public static byte[] encodeBookmarks(List<BookmarkEntry> entries) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (BookmarkEntry e : entries) {
            if (e.name().length > 0xffff) {
                throw new IllegalArgumentException("bookmark name is too long");
            }
            o.writeBytes(e.node());
            o.write(e.name().length >> 8);
            o.write(e.name().length);
            o.writeBytes(e.name());
        }
        return o.toByteArray();
    }

    /** Returns whether the node is twenty {@code 0xff} bytes ("must be absent" or "delete"). */
    public static boolean isAbsentMarker(byte[] node) {
        if (node.length != NODE) {
            return false;
        }
        for (byte x : node) {
            if (x != (byte) 0xff) {
                return false;
            }
        }
        return true;
    }

    /** Decodes {@code listkeys} lines ({@code key\tvalue} joined by {@code \n}, no trailing newline); an empty payload is an empty list and a line without a tab is a format error. */
    public static List<Key> decodeKeys(byte[] payload) throws BundleException {
        List<Key> out = new ArrayList<>();
        if (payload.length == 0) {
            return out;
        }
        int start = 0;
        for (int i = 0; i <= payload.length; i++) {
            if (i == payload.length || payload[i] == '\n') {
                int tab = -1;
                for (int j = start; j < i; j++) {
                    if (payload[j] == '\t') {
                        tab = j;
                        break;
                    }
                }
                if (tab < 0) {
                    throw bad("bad listkeys line");
                }
                out.add(new Key(Arrays.copyOfRange(payload, start, tab), Arrays.copyOfRange(payload, tab + 1, i)));
                start = i + 1;
            }
        }
        return out;
    }

    /** Encodes {@code listkeys} lines. */
    public static byte[] encodeKeys(List<Key> keys) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (int i = 0; i < keys.size(); i++) {
            if (i > 0) {
                o.write('\n');
            }
            o.writeBytes(keys.get(i).key());
            o.write('\t');
            o.writeBytes(keys.get(i).value());
        }
        return o.toByteArray();
    }

    /** Decodes a filenode list (repeated changeset node and hgtags node); a tail shorter than 40 bytes is dropped. */
    public static List<Fnode> decodeFnodes(byte[] payload) {
        List<Fnode> out = new ArrayList<>();
        for (int i = 0; i + 2 * NODE <= payload.length; i += 2 * NODE) {
            out.add(new Fnode(Arrays.copyOfRange(payload, i, i + NODE), Arrays.copyOfRange(payload, i + NODE, i + 2 * NODE)));
        }
        return out;
    }

    /** Encodes a filenode list. */
    public static byte[] encodeFnodes(List<Fnode> fnodes) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (Fnode f : fnodes) {
            o.writeBytes(f.changeset());
            o.writeBytes(f.hgtags());
        }
        return o.toByteArray();
    }

    /** Decodes a branch list (repeated u32 name length, u32 open count, u32 closed count, name, open nodes, closed nodes); inconsistent counts are a format error. */
    public static List<BranchEntry> decodeBranches(byte[] payload) throws BundleException {
        ByteBuffer b = ByteBuffer.wrap(payload);
        List<BranchEntry> out = new ArrayList<>();
        while (b.hasRemaining()) {
            if (b.remaining() < 12) {
                throw bad("bad branch cache");
            }
            long nl = b.getInt() & 0xffffffffL;
            long no = b.getInt() & 0xffffffffL;
            long nc = b.getInt() & 0xffffffffL;
            if (nl + (no + nc) * NODE > b.remaining()) {
                throw bad("bad branch cache");
            }
            byte[] name = new byte[(int) nl];
            b.get(name);
            List<byte[]> open = new ArrayList<>();
            List<byte[]> closed = new ArrayList<>();
            for (long i = 0; i < no; i++) {
                byte[] n = new byte[NODE];
                b.get(n);
                open.add(n);
            }
            for (long i = 0; i < nc; i++) {
                byte[] n = new byte[NODE];
                b.get(n);
                closed.add(n);
            }
            out.add(new BranchEntry(name, open, closed));
        }
        return out;
    }

    /** Encodes a branch list. */
    public static byte[] encodeBranches(List<BranchEntry> entries) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (BranchEntry e : entries) {
            o.writeBytes(ByteBuffer.allocate(12).putInt(e.name().length).putInt(e.open().size()).putInt(e.closed().size())
                    .array());
            o.writeBytes(e.name());
            e.open().forEach(o::writeBytes);
            e.closed().forEach(o::writeBytes);
        }
        return o.toByteArray();
    }

    /**
     * Computes the {@code return} value of {@code reply:changegroup}.
     *
     * @param headsBefore the head count before applying
     * @param headsAfter the head count after applying
     * @return 1+n when the heads grew by n, -1-n when they shrank by n, and 1 when unchanged; 0 is reserved for "nothing
     *     changed or failed"
     */
    public static int changegroupReturn(int headsBefore, int headsAfter) {
        int d = headsAfter - headsBefore;
        return d < 0 ? -1 + d : 1 + d;
    }
}
