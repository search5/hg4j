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
package io.github.search5.hg4j.internal.nodemap;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import io.github.search5.hg4j.internal.store.RepoLayout;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Read-only access to a persistent nodemap: the docket {@code <name>.n} and the data file {@code <name>-<uid>.nd}.
 *
 * <p>The revlog index is always authoritative. Lookups normally answer from the index; in strict mode the trie is compared
 * with the index and a mismatch raises a {@code CORRUPT} error.
 *
 * @implNote The data file is a sequence of 64-byte blocks, each holding 16 big-endian ints, one slot per hexadecimal digit of
 *     the node. The last block is the root. Slot values: {@code -1} is empty, a value {@code >= 0} is the number of a child
 *     block, and any other negative {@code v} is a leaf whose revision number is {@code -v-2}. The docket is a version byte
 *     ({@code 1}), a uid length byte, the tip revision (8 bytes), the data length (8 bytes), an 8-byte field that is not read
 *     here, the tip node length (8 bytes, must be 20), then the uid and the 20-byte tip node. The data file is mapped read-only and is
 *     never remapped; an instance describes the state of the docket at load time. Revisions added after the nodemap was
 *     written (beyond the docket tip) are absent from the trie and are not compared in strict mode.
 */
public final class PersistentNodemap {
    private static final int BLOCK = 64;
    private static final int MAX_DEPTH = 40;
    private static final int DOCKET_FIXED = 34;

    private final Revlog revlog;
    private final ByteBuffer data;
    private final int blocks;
    private final long tipRev;

    private PersistentNodemap(Revlog revlog, ByteBuffer data, int blocks, long tipRev) {
        this.revlog = revlog;
        this.data = data;
        this.blocks = blocks;
        this.tipRev = tipRev;
    }

    /** Result of parsing the docket: a usable nodemap, or the reason it cannot be used. */
    private record Loaded(@Nullable PersistentNodemap nodemap, @Nullable String problem) {}

    /**
     * Loads the docket {@code <name>.n} and its data file.
     *
     * @param layout repository layout
     * @param name revlog name that the nodemap belongs to
     * @param revlog the revlog the nodemap indexes
     * @return the nodemap, or {@code null} if the repository lacks the {@code persistent-nodemap} requirement, the files are
     *     missing, or they are unusable (damaged docket, short data file, tip not matching the revlog)
     * @throws IOException on an I/O failure other than a missing file
     */
    public static @Nullable PersistentNodemap load(RepoLayout layout, String name, Revlog revlog) throws IOException {
        return read(layout, name, revlog, false).nodemap();
    }

    /**
     * Loads the nodemap as seen inside a hook, before the transaction closes (the pending view).
     *
     * @param layout repository layout
     * @param name revlog name that the nodemap belongs to
     * @param revlog the revlog the nodemap indexes
     * @param pending if {@code true} and the pending docket {@code <name>.n.a} exists, it is read instead of the main docket
     * @return the nodemap, or {@code null} under the same conditions as {@link #load(RepoLayout, String, Revlog)}
     * @throws IOException on an I/O failure other than a missing file
     * @apiNote This matches Mercurial 7.2, which reads the pending docket when {@code HG_PENDING} is set: inside a hook,
     *     {@code debugnodemap --metadata} shows the tip from before the transaction closes.
     */
    public static @Nullable PersistentNodemap load(RepoLayout layout, String name, Revlog revlog, boolean pending)
            throws IOException {
        return read(layout, name, revlog, pending).nodemap();
    }

    private static Loaded read(RepoLayout layout, String name, Revlog revlog, boolean pending) throws IOException {
        if (!layout.has("persistent-nodemap")) {
            return new Loaded(null, null);
        }
        Path dir = layout.storeDir();
        byte[] docket;
        try {
            Path pendingDocket = dir.resolve(name + ".n.a");
            docket = Files.readAllBytes(pending && Files.exists(pendingDocket) ? pendingDocket : dir.resolve(name + ".n"));
        } catch (NoSuchFileException e) {
            return new Loaded(null, revlog.count() == 0 ? null : "nodemap docket is missing");
        }
        if (docket.length < DOCKET_FIXED || docket[0] != 1) {
            return new Loaded(null, "nodemap docket is malformed");
        }
        int uidLen = docket[1] & 0xff;
        ByteBuffer d = ByteBuffer.wrap(docket);
        long tipRev = d.getLong(2);
        long dataLen = d.getLong(10);
        long tipNodeLen = d.getLong(26);
        if (tipNodeLen != 20 || docket.length < DOCKET_FIXED + uidLen + 20 || dataLen < BLOCK || dataLen % BLOCK != 0
                || dataLen > Integer.MAX_VALUE) {
            return new Loaded(null, "nodemap docket is malformed");
        }
        String uid = new String(docket, DOCKET_FIXED, uidLen, StandardCharsets.ISO_8859_1);
        if (uid.isEmpty() || uid.contains("/") || uid.contains("\\") || uid.contains("\0")) {
            return new Loaded(null, "nodemap docket is malformed");
        }
        byte[] tipNode = Arrays.copyOfRange(docket, DOCKET_FIXED + uidLen, DOCKET_FIXED + uidLen + 20);
        if (tipRev < 0 || tipRev >= revlog.count() || !Arrays.equals(revlog.node((int) tipRev), tipNode)) {
            return new Loaded(null, "nodemap does not match the revlog");
        }
        try (FileChannel ch = FileChannel.open(dir.resolve(name + "-" + uid + ".nd"), StandardOpenOption.READ)) {
            if (ch.size() < dataLen) {
                return new Loaded(null, "nodemap data file is shorter than the docket says");
            }
            ByteBuffer map = ch.map(FileChannel.MapMode.READ_ONLY, 0, dataLen);
            return new Loaded(new PersistentNodemap(revlog, map, (int) (dataLen / BLOCK), tipRev), null);
        } catch (NoSuchFileException e) {
            return new Loaded(null, "nodemap data file is missing");
        }
    }

    /**
     * Looks a node up in the trie only, without consulting the revlog index.
     *
     * @param node 20-byte node id
     * @return the revision number, or {@code -1} if the node is absent (or {@code node} is not 20 bytes long)
     * @throws IOException if the trie is damaged (leaf past the revlog, block pointer out of range, or a path deeper than a
     *     node is long); the exception is a {@code CORRUPT} {@link RepoFormatException}
     */
    public int lookup(byte[] node) throws IOException {
        if (node.length != 20) {
            return -1;
        }
        int block = blocks - 1;
        for (int depth = 0; depth < MAX_DEPTH; depth++) {
            int nibble = (depth & 1) == 0 ? (node[depth >> 1] >> 4) & 15 : node[depth >> 1] & 15;
            int v = data.getInt(block * BLOCK + nibble * 4);
            if (v == -1) {
                return -1;
            }
            if (v < -1) {
                long rev = -(long) v - 2;
                if (rev >= revlog.count()) {
                    throw corrupt("nodemap leaf points past the revlog");
                }
                return Arrays.equals(revlog.node((int) rev), node) ? (int) rev : -1;
            }
            if (v >= blocks) {
                throw corrupt("nodemap block pointer is out of range");
            }
            block = v;
        }
        throw corrupt("nodemap trie is deeper than a node is long");
    }

    /**
     * Finds the revision number of a node.
     *
     * @param node 20-byte node id
     * @param strict whether to cross-check the trie against the index
     * @return the revision number from the index, or a negative value if the node is unknown
     * @throws IOException if {@code strict} is set and the trie disagrees with the index ({@code CORRUPT})
     * @implNote The answer always comes from the index. Revisions after the docket tip are not in the trie and are not
     *     compared.
     */
    public int find(byte[] node, boolean strict) throws IOException {
        int fromIndex = revlog.findByIndex(node);
        if (strict && (fromIndex < 0 || fromIndex <= tipRev)) {
            int t = lookup(node);
            if (t != fromIndex) {
                throw corrupt("nodemap disagrees with the revlog index");
            }
        }
        return fromIndex;
    }

    /**
     * One finding for the verify report.
     *
     * @param text description of the problem
     * @param aborts whether strict reads abort because of it (trie disagrees with the index); if {@code false}, strict reads
     *     still succeed
     */
    public record Problem(String text, boolean aborts) {}

    /**
     * Creates the cross-check used by strict reads.
     *
     * @param layout repository layout
     * @param name revlog name that the nodemap belongs to
     * @param revlog the revlog the nodemap indexes
     * @return the check, or {@code null} if no usable nodemap exists (no requirement, damaged docket, missing data file); in
     *     that case reads proceed normally
     * @throws IOException on an I/O failure while loading
     */
    public static Revlog.@Nullable NodeCheck strictCheck(RepoLayout layout, String name, Revlog revlog) throws IOException {
        return strictCheck(layout, name, revlog, false);
    }

    /**
     * Pending-view variant of {@link #strictCheck(RepoLayout, String, Revlog)}.
     *
     * @param layout repository layout
     * @param name revlog name that the nodemap belongs to
     * @param revlog the revlog the nodemap indexes
     * @param pending if {@code true}, the {@code <name>.n.a} docket is preferred when present
     * @return the check, or {@code null} if no usable nodemap exists
     * @throws IOException on an I/O failure while loading
     * @implNote The returned check wraps an {@link IOException} from the trie in an {@code UncheckedIOException}; nodes
     *     beyond the docket tip are skipped.
     */
    public static Revlog.@Nullable NodeCheck strictCheck(RepoLayout layout, String name, Revlog revlog, boolean pending)
            throws IOException {
        PersistentNodemap nm = load(layout, name, revlog, pending);
        if (nm == null) {
            return null;
        }
        return (node, found) -> {
            try {
                if (found < 0 || found <= nm.tipRev) {
                    if (nm.lookup(node) != found) {
                        throw corrupt("nodemap disagrees with the revlog index");
                    }
                }
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        };
    }

    /**
     * Lists what is wrong with the nodemap, for the verify report.
     *
     * @param layout repository layout
     * @param name revlog name that the nodemap belongs to
     * @param revlog the revlog the nodemap indexes
     * @return the findings; empty if the nodemap is healthy or the repository has no {@code persistent-nodemap} requirement
     * @throws IOException on an I/O failure while loading
     * @implNote Every revision up to the docket tip is resolved through the trie; the scan stops at the first failure.
     */
    public static List<Problem> problems(RepoLayout layout, String name, Revlog revlog) throws IOException {
        Loaded l = read(layout, name, revlog, false);
        List<Problem> out = new ArrayList<>();
        if (l.problem() != null) {
            out.add(new Problem(l.problem(), false));
        }
        PersistentNodemap nm = l.nodemap();
        if (nm != null) {
            for (int r = 0; r <= nm.tipRev; r++) {
                try {
                    if (nm.lookup(revlog.node(r)) != r) {
                        out.add(new Problem("nodemap does not resolve revision " + r, true));
                        break;
                    }
                } catch (RepoFormatException e) {
                    out.add(new Problem(e.getMessage(), true));
                    break;
                }
            }
        }
        return out;
    }

    private static RepoFormatException corrupt(String m) {
        return new RepoFormatException(HgErrorKind.CORRUPT, m);
    }
}
