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
package io.github.search5.hg4j.internal.write;

import io.github.search5.hg4j.internal.common.FileLinks;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.txn.Transaction;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Writer of the persistent nodemap: the docket {@code <name>.n} and the data file {@code <name>-<uid>.nd}, a trie stored as
 * 64-byte blocks with the root as the last block.
 *
 * <p>It either appends (changed blocks are copied and appended, the new root goes last, and writing starts only after the data
 * length recorded in the docket) or rebuilds the whole file under a new uid.
 *
 * @implNote The docket is replaced through {@code Transaction.publishReplace}, which calls {@code Transaction.backup}: the
 *     old docket is hard-linked or copied and listed in {@code journal.backupfiles}, and the new one is moved over it by rename
 *     at publication. The data file is in neither {@code journal} nor {@code journal.backupfiles}; the transaction only learns
 *     of a rebuilt data file through {@code noteNewFile} (permissions) and an abort callback that deletes it, and the old data
 *     file is deleted after the transaction closes. An append is not undone on rollback: readers trust the data length recorded
 *     in the docket, and the next writer truncates the file back to that length before appending. An append is turned into a rebuild when the unused bytes would reach a tenth of the data length, when the docket is
 *     missing or inconsistent with the changelog tip, or when the data file is not a regular file of the recorded size.
 */
final class NodemapWriter {
    private static final int BLOCK = 64;
    private static final int FIXED = 34;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Path dir;
    private final String name;
    private final Revlog old;
    private final List<byte[]> newNodes;
    private final int oldCount;

    // state read from the docket
    private int uidLen;
    private @Nullable String uid;
    /** Uid of the data file the docket pointed to, kept so that the old file is removed even when appending is impossible and the file is rewritten. */
    private @Nullable String docketUid;
    private long dataLen;
    private long unused;
    private int oldBlocks;
    private @Nullable RandomAccessFile oldFile;

    // new trie
    private final List<int[]> dirty = new ArrayList<>();
    private int[] root;
    private long cloned;

    private NodemapWriter(Path dir, String name, Revlog old, List<byte[]> newNodes) {
        this.dir = dir;
        this.name = name;
        this.old = old;
        this.newNodes = newNodes;
        this.oldCount = old.count();
    }

    /**
     * Called from the before-close callback: puts the docket publication and the data file write into the transaction. Does nothing
     * when the repository does not use {@code persistent-nodemap} or there are no new nodes.
     *
     * @param tx open transaction
     * @param layout repository layout
     * @param name revlog name (for example {@code 00changelog})
     * @param old the revlog as it was before the transaction
     * @param newNodes nodes added by the transaction, in revision order
     * @throws IOException if reading the old nodemap or writing fails
     */
    static void register(Transaction tx, RepoLayout layout, String name, Revlog old, List<byte[]> newNodes)
            throws IOException {
        if (!layout.has("persistent-nodemap") || newNodes.isEmpty()) {
            return;
        }
        new NodemapWriter(layout.storeDir(), name, old, newNodes).run(tx);
    }

    private byte[] nodeOf(int rev) {
        return rev < oldCount ? old.node(rev) : newNodes.get(rev - oldCount);
    }

    private void run(Transaction tx) throws IOException {
        boolean append = readDocket();
        if (append && !stillCompactAfterAppend()) {
            append = false;
        }
        String useUid;
        Path dataFile;
        int total = oldCount + newNodes.size();
        if (append) {
            useUid = uid;
            dataFile = dir.resolve(name + "-" + useUid + ".nd");
        } else {
            useUid = HexFormat.of().formatHex(randomBytes(4));
            dataFile = dir.resolve(name + "-" + useUid + ".nd");
            dirty.clear();
            oldBlocks = 0;
            root = newArray();
            cloned = 0;
            unused = 0;
            for (int r = 0; r < total; r++) {
                insert(nodeOf(r), r);
            }
        }
        long newBlocks = oldBlocks + dirty.size() + 1L;
        // nothing points at the new root, so it is written last, as the final block
        writeData(tx, dataFile, append);
        long newUnused = unused + cloned * BLOCK;
        byte[] tip = nodeOf(total - 1);
        byte[] docket = new byte[FIXED + useUid.length() + 20];
        ByteBuffer d = ByteBuffer.wrap(docket);
        d.put((byte) 1).put((byte) useUid.length()).putLong(total - 1).putLong(newBlocks * BLOCK).putLong(newUnused)
                .putLong(20);
        d.put(useUid.getBytes(StandardCharsets.US_ASCII)).put(tip);
        tx.publishReplace(Transaction.ORDER_CHANGELOG, "", name + ".n", docket, name + ".n.a");
        if (!append) {
            tx.noteNewFile(dataFile);
            tx.onAbort(t -> Files.deleteIfExists(dataFile));
            final String oldUid = docketUid;
            if (oldUid != null) {
                tx.onPostClose(t -> Files.deleteIfExists(dir.resolve(name + "-" + oldUid + ".nd")));
            }
        }
    }

    /**
     * Computes the blocks to append in advance.
     *
     * @return {@code false} when, after appending, the unused bytes would be a tenth of the data length or more (the caller then
     *     rewrites everything under a new uid); on {@code true}, {@code dirty}, {@code root} and {@code cloned} hold what to
     *     append
     */
    private boolean stillCompactAfterAppend() throws IOException {
        oldFile = new RandomAccessFile(dir.resolve(name + "-" + uid + ".nd").toFile(), "r");
        try {
            root = readBlock(oldBlocks - 1);
            cloned = 1;
            for (int r = oldCount; r < oldCount + newNodes.size(); r++) {
                insert(nodeOf(r), r);
            }
        } finally {
            oldFile.close();
            oldFile = null;
        }
        long length = (oldBlocks + dirty.size() + 1L) * BLOCK;
        return (unused + cloned * BLOCK) * 10 < length;
    }

    private static byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        RANDOM.nextBytes(b);
        return b;
    }

    /** Reads the docket; returns {@code true} when it is usable for appending, {@code false} when it is missing or inconsistent (rebuild). */
    private boolean readDocket() throws IOException {
        byte[] docket;
        try {
            docket = Files.readAllBytes(dir.resolve(name + ".n"));
        } catch (NoSuchFileException e) {
            return false;
        }
        if (docket.length < FIXED || docket[0] != 1) {
            return false;
        }
        uidLen = docket[1] & 0xff;
        ByteBuffer d = ByteBuffer.wrap(docket);
        long tipRev = d.getLong(2);
        dataLen = d.getLong(10);
        unused = d.getLong(18);
        if (d.getLong(26) != 20 || docket.length < FIXED + uidLen + 20 || dataLen < BLOCK || dataLen % BLOCK != 0
                || dataLen > Integer.MAX_VALUE || uidLen == 0) {
            return false;
        }
        String u = new String(docket, FIXED, uidLen, StandardCharsets.ISO_8859_1);
        if (u.contains("/") || u.contains("\0") || u.contains("\\")) {
            return false;
        }
        docketUid = u; // even if the docket is judged unusable and the data is rewritten under a new uid, this old data file is removed
        byte[] tipNode = Arrays.copyOfRange(docket, FIXED + uidLen, FIXED + uidLen + 20);
        if (tipRev != oldCount - 1 || oldCount == 0 || !Arrays.equals(old.node(oldCount - 1), tipNode)) {
            return false;
        }
        Path f = dir.resolve(name + "-" + u + ".nd");
        if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS) || Files.size(f) < dataLen) {
            return false;
        }
        uid = u;
        oldBlocks = (int) (dataLen / BLOCK);
        return true;
    }

    private static int[] newArray() {
        int[] b = new int[16];
        Arrays.fill(b, -1);
        return b;
    }

    private int[] readBlock(int id) throws IOException {
        byte[] raw = new byte[BLOCK];
        oldFile.seek((long) id * BLOCK);
        oldFile.readFully(raw);
        ByteBuffer b = ByteBuffer.wrap(raw);
        int[] a = new int[16];
        for (int i = 0; i < 16; i++) {
            a[i] = b.getInt(i * 4);
        }
        return a;
    }


    private static int nibble(byte[] node, int depth) {
        return (depth & 1) == 0 ? (node[depth >> 1] >> 4) & 15 : node[depth >> 1] & 15;
    }

    /** Adds a new block (its content lives in {@code dirty}) and returns its block number. */
    private int allocate(int[] content) {
        dirty.add(content);
        return oldBlocks + dirty.size() - 1;
    }

    /**
     * Inserts a node into the trie. Entries are 16 slots per block: -1 is empty, a value below -1 is a leaf holding revision
     * {@code -(v + 2)}, and a non-negative value is a child block number. Blocks of the old file are copied (cloned) before they
     * change.
     */
    private void insert(byte[] node, int rev) throws IOException {
        int[] b = root;
        for (int depth = 0; depth < 40; depth++) {
            int nib = nibble(node, depth);
            int v = b[nib];
            if (v == -1) {
                b[nib] = -(rev + 2);
                return;
            }
            if (v < -1) {
                int er = -v - 2;
                if (er == rev) {
                    return;
                }
                byte[] en = nodeOf(er);
                if (Arrays.equals(en, node)) {
                    return;
                }
                int[] child = newArray();
                child[nibble(en, depth + 1)] = v;
                b[nib] = allocate(child);
                b = child;
                continue;
            }
            int[] child;
            if (v >= oldBlocks) {
                child = dirty.get(v - oldBlocks);
            } else {
                child = readBlock(v).clone();
                cloned++;
                b[nib] = allocate(child);
            }
            b = child;
        }
        throw new IOException("nodemap trie deeper than a node is long");
    }

    private void writeData(Transaction tx, Path dataFile, boolean append) throws IOException {
        if (append && FileLinks.isShared(dataFile)) {
            // data shared through a hard link is replaced by a private copy before appending
            Path tmp = dataFile.resolveSibling(dataFile.getFileName() + ".copy");
            Files.deleteIfExists(tmp);
            Files.copy(dataFile, tmp, java.nio.file.StandardCopyOption.COPY_ATTRIBUTES);
            Files.move(tmp, dataFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        if (append && Files.size(dataFile) > dataLen) {
            try (RandomAccessFile f = new RandomAccessFile(dataFile.toFile(), "rw")) {
                f.setLength(dataLen);
            }
        }
        try (OutputStream out = new java.io.FileOutputStream(dataFile.toFile(), append)) {
            ByteBuffer buf = ByteBuffer.allocate(BLOCK);
            for (int[] b : dirty) {
                put(out, buf, b);
            }
            put(out, buf, root);
        }
    }

    private static void put(OutputStream out, ByteBuffer buf, int[] block) throws IOException {
        buf.clear();
        for (int v : block) {
            buf.putInt(v);
        }
        out.write(buf.array());
    }

}
