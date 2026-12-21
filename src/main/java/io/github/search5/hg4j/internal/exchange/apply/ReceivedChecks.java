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
package io.github.search5.hg4j.internal.exchange.apply;

import io.github.search5.hg4j.internal.query.ObjectFetch;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

/**
 * Validation of new revisions received by push, and of the pulled-revision subset for pull and unbundle: revision flags,
 * censorship tombstones, LFS pointers, manifest shape and file/directory conflicts, file revisions for entries that differ
 * from the parents, and the LFS and largefiles objects the new revisions refer to. The checks always run, independent of the
 * server's {@code server.validate} setting. A push rejection is a {@link PushRejection} of type abort whose message carries
 * only paths and object ids, never content or server paths.
 *
 * @implNote Checks are split by moment. Per revision ({@code checkReceived}, {@code checkPulledRevision}) only cheap tests run
 *     and facts are noted: arrived file revisions, manifest entries that need a file revision, and LFS node verification data.
 *     At the end of the request {@code verifyFileRevisions}, {@code verifyObjects} and {@code verifyPulledLfsNodes} use the
 *     noted facts. LFS verification data is kept per revision until the request ends, so it holds no pointer text (extra keys,
 *     copy paths): when copy information exists only a hash state primed with the parents and the copy header is kept. An
 *     LFS object referenced by several revisions is read once and fed to one digest per revision.
 */
final class ReceivedChecks {
    private static final HexFormat HEX = HexFormat.of();

    private final ChangeApplier a;
    private final ApplyJob job;

    /** Creates the checks for one request; the applier supplies already stored texts and revlogs. */
    ReceivedChecks(ChangeApplier a, ApplyJob job) {
        this.a = a;
        this.job = job;
    }


    /** Revision flag: the revision was censored and its text is a tombstone. */
    static final int FLAG_CENSORED = 0x8000;
    /** Revision flag: the text is an LFS pointer. */
    private static final int FLAG_LFS = 0x2000;
    /** Revision flag: the revision carries copy information. */
    private static final int FLAG_COPIES = 0x1000;
    /**
     * Node verification data for one LFS revision: the node must equal the hash recomputed from the object content. It is held
     * until the request ends, so the pointer text from the peer (extra keys, copy path) is not stored; when copy information
     * exists only the hash state {@code copied}, already fed with the parents and the copy header, is kept.
     */
    private record LfsNode(byte[] path, byte[] node, byte[] p1, byte[] p2, String oid, long size,
            java.security.@org.jspecify.annotations.Nullable MessageDigest copied) {}

    /** Revisions of the same path share one path array. */
    private final java.util.Map<java.nio.ByteBuffer, byte[]> lfsPaths = new java.util.HashMap<>();

    /**
     * Notes the verification data of one LFS revision for the end of the request.
     *
     * @implNote Paths of the same file share one array (a map keyed by content), so many revisions of one file do not hold many
     *     copies. When the pointer has copy information, the digest is primed here with the parents and the copy header
     *     ({@code \1\ncopy: ..\ncopyrev: ..\n\1\n}), so that no pointer text has to be kept; nodes and parents are cloned because the
     *     caller's arrays are reused.
     */
    private void noteLfsNode(byte[] filePath, byte[] node, byte[] p1, byte[] p2, io.github.search5.hg4j.internal.lfs.LfsPointer pointer) {
        byte[] path = lfsPaths.get(java.nio.ByteBuffer.wrap(filePath));
        if (path == null) {
            path = filePath.clone();
            lfsPaths.put(java.nio.ByteBuffer.wrap(path), path);
        }
        java.security.MessageDigest copied = null;
        byte[] copy = pointer.copyPath();
        String rev = pointer.copyRev();
        if (copy != null && rev != null) {
            copied = io.github.search5.hg4j.internal.revlog.NodeHash.start(p1, p2);
            copied.update(new byte[] {1, '\n'});
            copied.update("copy: ".getBytes(StandardCharsets.US_ASCII));
            copied.update(copy);
            copied.update("\ncopyrev: ".getBytes(StandardCharsets.US_ASCII));
            copied.update(rev.getBytes(StandardCharsets.US_ASCII));
            copied.update(new byte[] {'\n', 1, '\n'});
        }
        lfsNodes.add(new LfsNode(path, node.clone(), p1.clone(), p2.clone(), pointer.oid(), pointer.size(), copied));
    }

    private final List<LfsNode> lfsNodes = new ArrayList<>();
    /** File revisions received by this request (path, NUL, node in hex). */
    private final java.util.Set<String> arrived = new java.util.HashSet<>();
    /** File revisions that new manifests refer to and that differ from the parents (path, node in hex). */
    private final List<String[]> needed = new ArrayList<>();

    private static PushRejection bad(String message) {
        return new PushRejection(PushRejection.Type.ABORT, message);
    }

    private static io.github.search5.hg4j.internal.txn.TxnException pullBad(String message) {
        return new io.github.search5.hg4j.internal.txn.TxnException(io.github.search5.hg4j.errors.HgErrorKind.BAD_BUNDLE, message);
    }

    /** Whether an extension is on: listed in the requirements or enabled in the configuration (an entry disabled with {@code !} is off). */
    private boolean extensionOn(String name) {
        return io.github.search5.hg4j.internal.config.Extensions.isOn(name, job.repo.requirements(), job.repo.config().toConfigSet());
    }

    /** Returns whether the lfs extension is on for this repository. */
    private boolean lfsEnabled() {
        return extensionOn("lfs");
    }

    /**
     * Checks one revision received by push and notes what the end-of-request checks need.
     *
     * @throws PushRejection when the flags are unsupported, a censored revision lacks a tombstone, an LFS revision arrives in a
     *     repository without lfs or has an invalid pointer, or a new manifest is malformed
     * @implNote Only cheap, per-revision tests run here; facts needed later are noted: file revisions that arrived, manifest
     *     entries that need a file revision, and LFS verification data. Changelog and manifest revisions must have flags 0; the
     *     manifest text is parsed and shape-checked in {@code checkNewManifest}. For a file revision the allowed flags are censored,
     *     lfs and copies.
     */
    void checkReceived(ChangeApplier.Kind kind, byte[] filePath, byte[] node, byte[] p1, byte[] p2, int flags, byte[] text)
            throws IOException {
        if (kind != ChangeApplier.Kind.FILE) {
            if (flags != 0) {
                throw bad("unsupported revision flags");
            }
            if (kind == ChangeApplier.Kind.MANIFEST) {
                checkNewManifest(text, p1, p2);
            }
            return;
        }
        if ((flags & ~(FLAG_CENSORED | FLAG_LFS | FLAG_COPIES)) != 0) {
            throw bad("unsupported revision flags");
        }
        if ((flags & FLAG_CENSORED) != 0 && !isTombstone(text)) {
            throw bad("censored revision without a tombstone");
        }
        if ((flags & FLAG_LFS) != 0) {
            if (!lfsEnabled()) {
                throw bad("the repository does not accept lfs revisions");
            }
            try {
                noteLfsNode(filePath, node, p1, p2, io.github.search5.hg4j.internal.lfs.LfsPointer.parse(text));
            } catch (io.github.search5.hg4j.internal.lfs.PointerFormatException e) {
                throw bad("invalid lfs pointer");
            }
        }
        noteReceivedFile(filePath, node);
    }

    /**
     * Flag check for pull and unbundle. Rejected: {@code 0x4000} (ellipsis), every bit outside {@code 0x8000},
     * {@code 0x2000} and {@code 0x1000}, and {@code 0x8000} without a censorship tombstone text. {@code 0x2000} is accepted
     * (pointer shape and objects are checked separately). {@code 0x1000} is accepted for every kind; changelog and manifest
     * revisions carry no flag other than {@code 0x1000}.
     *
     * @implNote Failures are {@code BAD_BUNDLE} transaction errors, so the whole application is rolled back. Observed on
     *     Mercurial 7.2 with a version 3 changegroup: it also rejects {@code 0x4000} (without the narrow extension),
     *     {@code 0x8000} without a tombstone, {@code 0x2000} (without the lfs extension) and the bits {@code 0x0001} to
     *     {@code 0x0020}, but it accepts the bits {@code 0x0040} to {@code 0x0800} and stores them as zero, so this check is
     *     stricter than Mercurial for those six bits. A changelog revision with {@code 0x1000} is accepted by both.
     *     <p>Allowed difference, kept on purpose (security basis): a revision whose flag
     *     bits have no known meaning is not stored. Storing it with the bits dropped, as Mercurial does, would keep data this
     *     library cannot interpret, and a flag changes how the stored text is read.
     */
    static void checkPulledFlags(ChangeApplier.Kind kind, int flags, byte[] text)
            throws io.github.search5.hg4j.internal.txn.TxnException {
        if (flags == 0) {
            return;
        }
        if ((flags & ~(FLAG_CENSORED | FLAG_LFS | FLAG_COPIES)) != 0) {
            throw pullBad("unsupported revision flags");
        }
        if (kind != ChangeApplier.Kind.FILE) {
            if ((flags & ~FLAG_COPIES) != 0) {
                throw pullBad("unsupported revision flags");
            }
            return;
        }
        if ((flags & FLAG_CENSORED) != 0 && !hasCensoredMeta(text, text.length)) {
            throw pullBad("censored revision without a tombstone"); // hg: node ... is not censored
        }
        // The pointer shape is checked by the instance method checkPulledRevision, not here. Mercurial 7.2 does not reject a
        // malformed pointer on receive; this library does.
    }

    /**
     * Remaining check of a revision received by pull or unbundle: the text of a revision flagged {@code 0x2000} must be a valid
     * LFS pointer, otherwise the whole application is cancelled. A valid pointer is noted so that the node can later be
     * recomputed from the object content ({@link #verifyPulledLfsNodes}). Mercurial accepts malformed pointers and this
     * library's reads skip such revisions in listings; the library rejects them on receive instead. The flags themselves were
     * checked earlier by {@link #checkPulledFlags}.
     *
     * @implNote The rejection itself is what the code does (a {@code BAD_BUNDLE} error naming the file). Observed on
     *     Mercurial 7.2 with the lfs extension enabled: a revision flagged {@code 0x2000} whose text is not a pointer
     *     (for example {@code garbage}) is accepted on receive.
     */
    void checkPulledRevision(ChangeApplier.Kind kind, byte[] filePath, byte[] node, byte[] p1, byte[] p2, int flags, byte[] text)
            throws io.github.search5.hg4j.internal.txn.TxnException {
        if (kind != ChangeApplier.Kind.FILE || (flags & FLAG_LFS) == 0) {
            return;
        }
        try {
            noteLfsNode(filePath, node, p1, p2, io.github.search5.hg4j.internal.lfs.LfsPointer.parse(text));
        } catch (io.github.search5.hg4j.internal.lfs.PointerFormatException e) {
            throw pullBad("invalid lfs pointer: " + io.github.search5.hg4j.internal.common.TextDecoding.decode(filePath,
                    java.nio.charset.StandardCharsets.ISO_8859_1));
        }
    }

    /**
     * Pull and unbundle: recomputes the node of every received LFS revision from the LFS objects already in the repository
     * (including those just fetched) and rejects a mismatch. A revision whose object is missing or has another size is skipped,
     * because a pull is not cancelled when objects cannot be fetched.
     *
     * @implNote The noted data is always cleared afterwards, even on failure.
     */
    void verifyPulledLfsNodes() throws IOException {
        if (lfsNodes.isEmpty()) {
            return;
        }
        try {
            verifyLfsNodes(io.github.search5.hg4j.internal.lfs.LfsObjectDir.of(job.repo.layout()), null, true);
        } finally {
            lfsNodes.clear();
            lfsPaths.clear();
        }
    }

    /**
     * Tells whether the stored text has a {@code \1\n} header whose metadata has the key {@code censored}. The header starts with
     * {@code \1\n}, ends at the next {@code \1\n}, and each line is {@code key: value}; a malformed line gives false. Only the
     * first {@code len} bytes are examined.
     *
     * @implNote Used on stored base text; see the streaming variant for the memory behavior.
     */
    static boolean hasCensoredMeta(byte[] text, int len) {
        try {
            return hasCensoredMeta(new java.io.ByteArrayInputStream(text, 0, len));
        } catch (IOException ex) {
            throw new java.io.UncheckedIOException(ex);
        }
    }

    /**
     * The same decision made by streaming over the whole base text. Reading stops at the header end marker; memory use is one
     * read buffer plus a few line-state fields (a large text without a marker is read to the end but never accumulated).
     *
     * @implNote A small state machine: the byte after the header start {@code \1\n} is held back one position so that a {@code \1}
     *     followed by {@code \n} can be recognized as the header end instead of a line byte. Only the first 8 bytes of each line
     *     are kept to test the key {@code censored}, and the key is accepted only when the {@code ": "} separator directly follows the eight-character key.
     */
    static boolean hasCensoredMeta(InputStream in) throws IOException {
        byte[] buf = new byte[1 << 16];
        long index = 0;
        int pending = -1; // a byte not yet counted as a line byte (if the next byte is \n and this one is \1, it is the header end marker)
        int lineLen = 0;
        int prev = -1;
        int sepPos = -1;
        byte[] first8 = new byte[8];
        boolean found = false;
        int n;
        while ((n = in.read(buf)) > 0) {
            for (int k = 0; k < n; k++) {
                byte b = buf[k];
                long at = index++;
                if (at == 0) {
                    if (b != 1) {
                        return false;
                    }
                    continue;
                }
                if (at == 1) {
                    if (b != '\n') {
                        return false;
                    }
                    continue;
                }
                if (pending == 1 && b == '\n') {
                    // header end: finish the last line if it is not empty
                    if (lineLen > 0 && sepPos < 0) {
                        return false;
                    }
                    return found || lineLen > 0 && sepPos == 8 && isCensoredKey(first8);
                }
                if (pending >= 0) {
                    if (pending == '\n') {
                        if (sepPos < 0) {
                            return false;
                        }
                        if (sepPos == 8 && isCensoredKey(first8)) {
                            found = true;
                        }
                        lineLen = 0;
                        prev = -1;
                        sepPos = -1;
                    } else {
                        if (lineLen < 8) {
                            first8[lineLen] = (byte) pending;
                        }
                        if (pending == ' ' && prev == ':' && sepPos < 0) {
                            sepPos = lineLen - 1;
                        }
                        prev = pending;
                        lineLen++;
                    }
                }
                pending = b;
            }
        }
        return false; // no header end marker
    }

    /** Returns whether the first eight bytes of a header line spell {@code censored}. */
    private static boolean isCensoredKey(byte[] first8) {
        return new String(first8, StandardCharsets.ISO_8859_1).equals("censored");
    }

    /** Records that a file revision arrived (also called by the path that stores large files by streaming). */
    void noteReceivedFile(byte[] filePath, byte[] node) {
        arrived.add(new String(filePath, StandardCharsets.ISO_8859_1) + "\0" + HEX.formatHex(node));
    }

    /**
     * Returns whether the text looks like a censorship tombstone: it starts with {@code \1\ncensored:} and ends with {@code \n\1\n}.
     * This is the stricter, text-only form used for a push; the header is not parsed line by line.
     */
    private static boolean isTombstone(byte[] text) {
        byte[] head = "\1\ncensored:".getBytes(StandardCharsets.ISO_8859_1);
        if (text.length < head.length + 3) {
            return false;
        }
        for (int i = 0; i < head.length; i++) {
            if (text[i] != head[i]) {
                return false;
            }
        }
        return text[text.length - 3] == '\n' && text[text.length - 2] == 1 && text[text.length - 1] == '\n';
    }

    /**
     * Checks a new manifest's format and file/directory conflicts, and notes entries that differ from the parents.
     *
     * @throws PushRejection when the manifest does not parse, entries are not strictly sorted, a node is not 40 lowercase hex digits,
     *     a flag is not empty, {@code x} or {@code l}, or a path is both a file and a folder
     * @implNote Entries are compared as unsigned bytes. The folder test checks every {@code /}-prefix of every path against a hash
     *     set of all paths, so it is linear in the total path length. The parent manifests are looked up through the applier's
     *     texts (a parent that is not known is skipped, so all its entries count as new); entries that equal a parent entry need no
     *     file revision in this request. The noted list is checked by {@link #verifyFileRevisions}.
     */
    private void checkNewManifest(byte[] text, byte[] p1, byte[] p2) throws IOException {
        List<io.github.search5.hg4j.internal.format.ManifestEntry> es;
        try {
            es = io.github.search5.hg4j.internal.format.ManifestCodec.parse(text);
        } catch (IOException | RuntimeException e) {
            throw bad("malformed manifest");
        }
        byte[] prev = null;
        java.util.HashSet<String> files = new java.util.HashSet<>(es.size() * 2);
        for (var e : es) {
            if (prev != null && Arrays.compareUnsigned(prev, e.path()) >= 0) {
                throw bad("manifest entries are not sorted or are duplicated");
            }
            prev = e.path();
            if (!e.node().matches("[0-9a-f]{40}") || !(e.flag().isEmpty() || e.flag().equals("x") || e.flag().equals("l"))) {
                throw bad("malformed manifest entry");
            }
            files.add(new String(e.path(), StandardCharsets.ISO_8859_1));
        }
        for (var e : es) {
            byte[] path = e.path();
            for (int i = 0; i < path.length; i++) {
                if (path[i] == '/' && files.contains(new String(path, 0, i, StandardCharsets.ISO_8859_1))) {
                    throw bad("a file and a folder have the same name in a manifest");
                }
            }
        }
        // entries that differ from the parents need a file revision in this request or in the repository
        java.util.Map<String, String> parentNodes = new java.util.HashMap<>();
        for (byte[] par : new byte[][] {p1, p2}) {
            if (PushLogic.isZero(par)) {
                continue;
            }
            byte[] pt = a.knownText("00manifest.i", par);
            if (pt == null) {
                continue;
            }
            for (var pe : io.github.search5.hg4j.internal.format.ManifestCodec.parse(pt)) {
                parentNodes.merge(new String(pe.path(), StandardCharsets.ISO_8859_1), pe.node(), (x, y) -> x + "," + y);
            }
        }
        for (var e : es) {
            String path = new String(e.path(), StandardCharsets.ISO_8859_1);
            String pn = parentNodes.get(path);
            if (pn == null || !java.util.Arrays.asList(pn.split(",")).contains(e.node())) {
                needed.add(new String[] {path, e.node()});
            }
        }
    }

    /**
     * End-of-request check that every file revision referenced by the new manifests exists, in this request or in the repository.
     * The error names the first missing one in manifest order.
     *
     * @implNote Missing candidates are grouped by path so that each file's revlog index is opened once, even if many manifests
     *     alternate between the same old revisions; the lowest position in the noted list wins, which is the first in manifest
     *     order. The message ends with {@code run hg verify}.
     */
    void verifyFileRevisions() throws IOException {
        // open each file's index only once, even when many manifests alternate between the same old revisions
        java.util.Map<String, List<Integer>> byPath = new java.util.LinkedHashMap<>();
        for (int i = 0; i < needed.size(); i++) {
            String[] n = needed.get(i);
            if (!arrived.contains(n[0] + "\0" + n[1])) {
                byPath.computeIfAbsent(n[0], k -> new ArrayList<>(1)).add(i);
            }
        }
        int first = Integer.MAX_VALUE; // report the missing one that appeared first in the manifest
        for (java.util.Map.Entry<String, List<Integer>> e : byPath.entrySet()) {
            io.github.search5.hg4j.internal.revlog.Revlog log = a.storeRevlog("data/" + e.getKey() + ".i");
            for (int i : e.getValue()) {
                if (i < first && (log == null || log.find(HEX.parseHex(needed.get(i)[1])) < 0)) {
                    first = i;
                }
            }
        }
        if (first != Integer.MAX_VALUE) {
            String[] n = needed.get(first);
            throw bad("missing file data for " + new String(n[0].getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8) + ":"
                    + n[1] + " - run hg verify");
        }
    }

    /** Returns whether the largefiles extension is on for this repository. */
    boolean largefilesEnabled() {
        return extensionOn("largefiles");
    }

    /**
     * Requires that the objects referenced by new file revisions exist (for a server that serves LFS or has largefiles). A
     * malformed standin and an unreadable pointer are rejected too. Messages carry the path and the object id, never content or
     * server paths.
     *
     * @implNote An object found only in the user cache is accepted and linked into the repository, because reception is a write
     *     request. The application's LFS switch overrides the configuration: {@code DISABLED} skips the check, {@code
     *     FOLLOW_CONFIG} follows the server's lfs serve setting.
     *
     * @implNote The wants list is extended while it is walked: an LFS-verified standin also queues the large file it names, so a
     *     worklist index is used instead of an iterator. Objects found in the user cache are linked (adopted) into the repository
     *     rather than copied, and a failed link counts as missing. After the loop the node of every noted LFS revision is verified
     *     by {@link #verifyLfsNodes}, and the noted data is cleared.
     */
    void verifyObjects(List<io.github.search5.hg4j.internal.query.ObjectFetch.Want> wants) throws IOException {
        boolean lfs = lfsEnabled();
        io.github.search5.hg4j.server.LfsServing mode = job.push == null ? io.github.search5.hg4j.server.LfsServing.FOLLOW_CONFIG
                : job.push.lfsServing;
        if (mode == io.github.search5.hg4j.server.LfsServing.DISABLED) {
            lfs = false; // the application's switch off skips the check regardless of the configuration
        } else if (lfs && mode == io.github.search5.hg4j.server.LfsServing.FOLLOW_CONFIG) {
            lfs = new io.github.search5.hg4j.internal.config.ServerSettings(job.repo.config().toConfigSet()).lfsServe();
        }
        boolean large = largefilesEnabled();
        io.github.search5.hg4j.internal.lfs.LfsObjectDir lfsRepo = io.github.search5.hg4j.internal.lfs.LfsObjectDir.of(job.repo.layout());
        io.github.search5.hg4j.internal.lfs.LfsObjectDir lfsCache = lfs
                ? io.github.search5.hg4j.internal.lfs.LfsObjectDir.userCache(job.repo.config(), job.repo.environment().environmentVariables())
                : null;
        io.github.search5.hg4j.internal.lfs.LargefileDir largeRepo = io.github.search5.hg4j.internal.lfs.LargefileDir.of(job.repo.layout());
        io.github.search5.hg4j.internal.lfs.LargefileDir largeCache = large
                ? io.github.search5.hg4j.internal.lfs.LargefileDir.userCache(job.repo.config(), job.repo.environment().environmentVariables())
                : null;
        List<io.github.search5.hg4j.internal.query.ObjectFetch.Want> pending = new ArrayList<>(wants);
        for (int next = 0; next < pending.size(); next++) {
            var w = pending.get(next);
            String path = io.github.search5.hg4j.internal.common.TextDecoding.decode(w.path(), java.nio.charset.StandardCharsets.ISO_8859_1);
            String id = w.id();
            if (!w.largefile()) {
                if (!lfs) {
                    addStandinTarget(pending, w, large);
                    continue;
                }
                if (id == null) {
                    throw bad("cannot read the lfs pointer of " + path);
                }
                long len = lfsRepo.length(id);
                if (len < 0 && lfsCache != null && lfsCache.length(id) == w.size()) {
                    // an object in the cache counts as present and is linked into the repository (reception is a write request)
                    try {
                        lfsRepo.adopt(lfsCache.path(id), id, w.size());
                    } catch (IOException | RuntimeException e) {
                        throw bad("lfs object " + id + " of " + path + " is missing or has a different size");
                    }
                    len = lfsRepo.length(id);
                }
                if (len < 0 || len != w.size()) {
                    throw bad("lfs object " + id + " of " + path + " is missing or has a different size");
                }
                addStandinTarget(pending, w, large);
            } else {
                if (!large) {
                    continue;
                }
                if (id == null) {
                    throw bad("invalid largefile standin " + path);
                }
                if (largeRepo.length(id) < 0) {
                    boolean linked = false;
                    if (largeCache != null && largeCache.length(id) >= 0) {
                        try {
                            largeRepo.adopt(largeCache.path(id), id, -1);
                            linked = true;
                        } catch (IOException | RuntimeException e) {
                            linked = false;
                        }
                    }
                    if (!linked) {
                        throw bad("largefile object " + id + " of " + path + " is missing");
                    }
                }
            }
        }
        if (lfs) {
            verifyLfsNodes(lfsRepo, lfsCache, false);
        }
        lfsNodes.clear();
        lfsPaths.clear();
    }

    /** For an LFS-verified standin, also queues the large file named by the value read from the object (only when largefiles is on). */
    private void addStandinTarget(List<io.github.search5.hg4j.internal.query.ObjectFetch.Want> pending,
            io.github.search5.hg4j.internal.query.ObjectFetch.Want w, boolean large) throws IOException {
        if (large) {
            var target = io.github.search5.hg4j.internal.query.ObjectFetch.standinTarget(job.repo.layout(), w);
            if (target != null) {
                pending.add(target);
            }
        }
    }

    /**
     * Recomputes the node of each LFS revision from the object content (preceded by a header built from the copy information
     * when the pointer has any) and requires it to equal the node the sender gave. A revision whose pointer oid was swapped for
     * another object of the same size would break the repository's verify, so it is rejected. The object is streamed, and
     * <b>an object referenced by several revisions is read once</b>: each revision keeps its own digest (parents and header
     * differ) and every chunk is fed to all of them. An object that is missing from the repository (and the enabled cache) or
     * has another size is rejected even when the revision is not referenced by a new changeset and so was not in the earlier
     * object check.
     *
     * @param skipMissing true for pull, where a revision whose object is not present is skipped instead of rejected
     * @implNote Heap use is one 64 KiB buffer plus one digest per revision of the object being read; the object is never loaded
     *     whole. If the object text itself starts with {@code \1\n}, a {@code \1\n\1\n} escape is hashed in front, the way the
     *     stored text of such a revision is framed. A mismatch is {@code BAD_BUNDLE} for pull and an {@code ABORT} rejection for push.
     */
    private void verifyLfsNodes(io.github.search5.hg4j.internal.lfs.LfsObjectDir lfsRepo,
            io.github.search5.hg4j.internal.lfs.LfsObjectDir lfsCache, boolean skipMissing) throws IOException {
        java.util.Map<String, List<LfsNode>> byOid = new java.util.LinkedHashMap<>();
        for (LfsNode n : lfsNodes) {
            byOid.computeIfAbsent(n.oid(), k -> new ArrayList<>()).add(n);
        }
        for (java.util.Map.Entry<String, List<LfsNode>> e : byOid.entrySet()) {
            String oid = e.getKey();
            List<LfsNode> group = e.getValue();
            long size = group.get(0).size();
            Path file = lfsRepo.path(oid);
            if (!Files.isRegularFile(file) && lfsCache != null && lfsCache.length(oid) == size) {
                try {
                    lfsRepo.adopt(lfsCache.path(oid), oid, size);
                } catch (IOException | RuntimeException ex) {
                    // rejected below as missing
                }
            }
            if (skipMissing && (!Files.isRegularFile(file) || Files.size(file) != size)) {
                continue; // pull: a revision without its object yet is no reason to cancel
            }
            if (!Files.isRegularFile(file) || Files.size(file) != size) {
                throw bad("lfs object " + oid + " of " + new String(group.get(0).path(), StandardCharsets.UTF_8)
                        + " is missing or has a different size");
            }
            java.security.MessageDigest[] mds = new java.security.MessageDigest[group.size()];
            byte[] first = new byte[2];
            int firstLen;
            try (java.io.InputStream peek = Files.newInputStream(file)) {
                firstLen = peek.readNBytes(first, 0, 2);
            }
            boolean startsWithMarker = firstLen == 2 && first[0] == 1 && first[1] == '\n';
            for (int i = 0; i < mds.length; i++) {
                LfsNode n = group.get(i);
                java.security.MessageDigest copied = n.copied();
                if (copied != null) {
                    mds[i] = copied;
                } else {
                    mds[i] = io.github.search5.hg4j.internal.revlog.NodeHash.start(n.p1(), n.p2());
                    if (startsWithMarker) {
                        mds[i].update(new byte[] {1, '\n', 1, '\n'});
                    }
                }
            }
            try (java.io.InputStream in = new java.io.BufferedInputStream(Files.newInputStream(file), 1 << 16)) {
                byte[] buf = new byte[1 << 16];
                int r;
                while ((r = in.read(buf)) >= 0) {
                    for (java.security.MessageDigest md : mds) {
                        md.update(buf, 0, r);
                    }
                }
            }
            for (int i = 0; i < mds.length; i++) {
                if (!Arrays.equals(mds[i].digest(), group.get(i).node())) {
                    String msg = "integrity check failed for the lfs revision of "
                            + io.github.search5.hg4j.internal.common.TextDecoding.decode(group.get(i).path(), java.nio.charset.StandardCharsets.ISO_8859_1) + ": the object does not match the node";
                    throw skipMissing ? pullBad(msg) : bad(msg);
                }
            }
        }
    }
}
