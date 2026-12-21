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
package io.github.search5.hg4j.internal.sig;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import io.github.search5.hg4j.internal.query.FilelogReads;
import io.github.search5.hg4j.internal.query.QueryException;
import io.github.search5.hg4j.internal.query.RepoState;
import io.github.search5.hg4j.internal.revlog.Filelog;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.store.StoreFiles;
import io.github.search5.hg4j.model.SigFileKind;
import io.github.search5.hg4j.model.SigLine;
import io.github.search5.hg4j.model.SignatureEntry;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import org.jspecify.annotations.Nullable;

/**
 * Reads and verifies the signatures of the {@code .hgsigs} filelog heads and of {@code .hg/localsigs}.
 *
 * @apiNote Read only: nothing is written and no lock is taken. Entries come in a fixed order: first the heads of the
 *     {@code .hgsigs} filelog, highest filelog revision first, then {@code localsigs}; within one file, in line order.
 * @implNote Lines are parsed as a stream, so memory does not grow with file size. Within one read, the verdict for the same
 *     {@code (node, signature)} pair is computed once and cached (the cache is cleared at 4096 entries).
 */
public final class SigReader {
    private static final byte[] SIGS = ".hgsigs".getBytes(StandardCharsets.US_ASCII);
    private static final int SMALL = 1 << 20;
    private static final HexFormat HEX = HexFormat.of();

    private SigReader() {}

    /** Iterator over signature entries. Closing it releases the file being read and any producer thread. */
    public interface EntryStream extends Iterator<SignatureEntry>, AutoCloseable {
        /** Releases the underlying file and producer thread; no further entries are returned. */
        @Override
        void close();
    }

    /**
     * Streams every entry, including lines that have a problem (status carries the problem).
     *
     * @param st repository state
     * @param includeSecret whether secret changesets are visible
     * @param keys known public keys
     * @param now evaluation time for expiry
     * @return the entry stream; the caller must close it
     * @throws IOException if the {@code .hgsigs} filelog cannot be opened or its heads cannot be determined
     */
    public static EntryStream entries(RepoState st, boolean includeSecret, PublicKeys keys, Instant now) throws IOException {
        return entries(st, scopeOf(includeSecret), keys, now);
    }

    /** Same as the {@code boolean} form, with the full read scope (a hidden target line is then read normally). */
    public static EntryStream entries(RepoState st, io.github.search5.hg4j.HgScope scope, PublicKeys keys, Instant now) throws IOException {
        return new Entries(st, scope, keys, now, null);
    }

    private static io.github.search5.hg4j.HgScope scopeOf(boolean includeSecret) {
        return includeSecret ? io.github.search5.hg4j.HgScope.INCLUDING_SECRET : io.github.search5.hg4j.HgScope.VISIBLE;
    }

    /**
     * Streams only the entries whose node field equals the given target (compared as 40 lower-case hex digits).
     *
     * @param st repository state
     * @param includeSecret whether secret changesets are visible
     * @param keys known public keys
     * @param now evaluation time for expiry
     * @param target node of the changeset whose signatures are wanted
     * @return the entry stream; the caller must close it
     * @throws IOException if the target is unknown in the default scope ({@link QueryException} with
     *     {@link HgErrorKind#UNKNOWN}) or hidden, or if reading fails
     */
    public static EntryStream entries(RepoState st, boolean includeSecret, PublicKeys keys, Instant now, byte[] target)
            throws IOException {
        return entries(st, scopeOf(includeSecret), keys, now, target);
    }

    /** Same as the {@code boolean} form, with the full read scope. */
    public static EntryStream entries(RepoState st, io.github.search5.hg4j.HgScope scope, PublicKeys keys, Instant now, byte[] target)
            throws IOException {
        return new Entries(st, scope, keys, now, checkTarget(st, scope, target));
    }

    private static String checkTarget(RepoState st, io.github.search5.hg4j.HgScope scope, byte[] target) throws IOException {
        boolean includeSecret = scope.includesSecret();
        if (io.github.search5.hg4j.internal.write.PhaseWriter.isZero(target)) {
            // the zero node is the null revision: Mercurial's sigcheck also gives an empty result ("no valid signature"); such a target can never be signed, so a matching line is judged as an unknown node
            return HEX.formatHex(target);
        }
        int rev = st.revlog().find(target);
        if (rev < 0 || !includeSecret && st.phases()[rev] >= 2) {
            throw new QueryException(HgErrorKind.UNKNOWN, "unknown revision");
        }
        if (!scope.includesHidden() && st.isHidden(rev)) {
            throw io.github.search5.hg4j.internal.query.HiddenText.error(st, rev, HEX.formatHex(target), includeSecret);
        }
        return HEX.formatHex(target);
    }

    /**
     * Returns only the valid signatures.
     *
     * @param st repository state
     * @param includeSecret whether secret changesets are visible
     * @param keys known public keys
     * @param now evaluation time for expiry
     * @param target node to restrict the result to, or {@code null} for all changesets
     * @return valid entries ordered by target revision, highest first; within one target, in stream order
     * @throws IOException if reading fails, or if {@code target} is not visible in the scope: {@link QueryException} with
     *     {@link HgErrorKind#UNKNOWN} for a secret or missing changeset, {@code HIDDEN} for a hidden one
     */
    public static List<SignatureEntry> valid(RepoState st, boolean includeSecret, PublicKeys keys, Instant now,
            byte @Nullable [] target) throws IOException {
        return valid(st, scopeOf(includeSecret), keys, now, target);
    }

    /** Same as the {@code boolean} form, with the full read scope. */
    public static List<SignatureEntry> valid(RepoState st, io.github.search5.hg4j.HgScope scope, PublicKeys keys, Instant now,
            byte @Nullable [] target) throws IOException {
        String targetHex = target == null ? null : checkTarget(st, scope, target);
        List<SignatureEntry> out = new ArrayList<>();
        Entries it = new Entries(st, scope, keys, now, targetHex);
        try {
            while (it.hasNext()) {
                SignatureEntry e = it.next();
                if (e.status().isValid()) {
                    out.add(e);
                }
            }
        } finally {
            it.close();
        }
        out.sort(Comparator.comparingLong(SignatureEntry::targetRevision).reversed());
        return out;
    }

    // ---- choosing heads ----

    private static @Nullable Filelog openSigsFilelog(RepoState st) throws IOException {
        RepoLayout l = st.repo().layout();
        byte[] idx = StoreFiles.filelogIndex(l, SIGS);
        if (!Files.exists(StoreFiles.resolve(l, idx))) {
            return null;
        }
        return st.filelog(SIGS);
    }

    /**
     * Filelog revisions to read: the heads of the {@code .hgsigs} filelog that are visible in the current scope.
     *
     * @return filelog revision numbers, highest first
     * @implNote A revision is dropped when its link revision lies beyond the visible changelog (it belongs to a transaction
     *     that has not finished) or, unless secret changesets are included, when the changeset that introduced it is secret
     *     and no non-secret changeset carries that same file revision in its manifest. Heads are then the remaining revisions
     *     without a remaining child.
     */
    static int[] heads(RepoState st, Filelog fl, boolean includeSecret) throws IOException {
        Revlog rl = fl.revlog();
        int n = rl.count();
        BitSet in = new BitSet(n);
        in.set(0, n);
        for (int r = 0; r < n; r++) {
            // a revision linked beyond the visible changelog belongs to an unfinished transaction
            if (rl.linkRev(r) >= st.count()) {
                in.clear(r);
            }
        }
        if (!includeSecret) {
            byte[] phases = st.phases();
            BitSet pending = new BitSet(n);
            int minLink = Integer.MAX_VALUE;
            for (int r = 0; r < n; r++) {
                int link = rl.linkRev(r);
                if (link >= 0 && link < phases.length && phases[link] >= 2) {
                    pending.set(r);
                    minLink = Math.min(minLink, link);
                }
            }
            if (!pending.isEmpty()) {
                // even if the first changeset is secret, read the revision when a non-secret changeset carries it unchanged
                Map<String, Integer> byNode = new HashMap<>();
                for (int r = pending.nextSetBit(0); r >= 0; r = pending.nextSetBit(r + 1)) {
                    byNode.put(HEX.formatHex(rl.node(r)), r);
                }
                BitSet rescued = new BitSet(n);
                for (int c = minLink + 1; c < phases.length && !byNode.isEmpty(); c++) {
                    if (phases[c] >= 2) {
                        continue;
                    }
                    var m = st.manifest(c);
                    int line = m.find(SIGS);
                    if (line >= 0) {
                        Integer r = byNode.remove(m.nodeHex(line));
                        if (r != null) {
                            rescued.set(r);
                        }
                    }
                }
                pending.andNot(rescued);
                in.andNot(pending);
            }
        }
        BitSet hasChild = new BitSet(n);
        for (int r = in.nextSetBit(0); r >= 0; r = in.nextSetBit(r + 1)) {
            int p1 = rl.p1(r);
            int p2 = rl.p2(r);
            if (p1 >= 0 && in.get(p1)) {
                hasChild.set(p1);
            }
            if (p2 >= 0 && in.get(p2)) {
                hasChild.set(p2);
            }
        }
        List<Integer> heads = new ArrayList<>();
        for (int r = n - 1; r >= 0; r--) {
            if (in.get(r) && !hasChild.get(r)) {
                heads.add(r);
            }
        }
        return heads.stream().mapToInt(Integer::intValue).toArray();
    }

    // ---- entry stream ----

    /** Walks the chosen heads and then {@code localsigs}, translating each parsed line into one or more entries. */
    private static final class Entries implements EntryStream {
        private final RepoState st;
        private final boolean includeSecret;
        private final boolean showHidden;
        private final PublicKeys keys;
        private final Instant now;
        private final @Nullable String targetHex;
        private final @Nullable Filelog filelog;
        private final int[] heads;
        private int nextHead;
        private boolean localDone;
        private @Nullable LineStream lines;
        private @Nullable InputStream localIn;
        private SignatureEntry.@Nullable Source source;
        private final ArrayDeque<SignatureEntry> ready = new ArrayDeque<>();
        private final Map<String, List<SigResult>> cache = new HashMap<>();

        Entries(RepoState st, io.github.search5.hg4j.HgScope scope, PublicKeys keys, Instant now, @Nullable String targetHex)
                throws IOException {
            this.st = st;
            this.includeSecret = scope.includesSecret();
            this.showHidden = scope.includesHidden();
            this.keys = keys;
            this.now = now;
            this.targetHex = targetHex;
            this.filelog = openSigsFilelog(st);
            this.heads = filelog == null ? new int[0] : heads(st, filelog, scope.includesSecret());
        }

        private static SignatureEntry unreadable(SignatureEntry.Source source) {
            return new SignatureEntry(source, 0, "", -1, SignatureEntry.Status.UNREADABLE, null, null, null, null, null, new byte[0]);
        }

        /** Tells whether the line stream has a next line. If the revision content cannot be read (missing LFS object, corruption), only that revision is reported as one UNREADABLE entry and its stream is closed. */
        private boolean nextLineOrUnreadable() {
            try {
                return lines != null && lines.hasNext();
            } catch (UncheckedIOException e) {
                if (e.getCause() instanceof QueryException || e.getCause() instanceof RepoFormatException) {
                    closeLines();
                    ready.add(unreadable(source));
                    return false;
                }
                throw e;
            }
        }

        private void advance() {
            while (ready.isEmpty()) {
                if (nextLineOrUnreadable()) {
                    translate(lines.next());
                    continue;
                }
                if (!ready.isEmpty()) {
                    return;
                }
                closeLines();
                if (!openNext()) {
                    return;
                }
            }
        }

        private void closeLines() {
            if (lines != null) {
                lines.close();
                lines = null;
            }
            if (localIn != null) {
                try {
                    localIn.close();
                } catch (IOException e) {
                    // read-only file: a failed close has nothing to report
                }
                localIn = null;
            }
        }

        private boolean openNext() {
            try {
                if (filelog != null && nextHead < heads.length) {
                    int rev = heads[nextHead++];
                    Revlog rl = filelog.revlog();
                    String node12 = HEX.formatHex(rl.node(rev)).substring(0, 12);
                    source = new SignatureEntry.Source(SigFileKind.HGSIGS, node12);
                    if ((rl.flags(rev) & Revlog.FLAG_CENSORED) != 0) {
                        ready.add(new SignatureEntry(source, 0, "", -1, SignatureEntry.Status.CENSORED, null, null, null, null,
                                null, new byte[0]));
                        return true;
                    }
                    boolean lfs = FilelogReads.isLfs(st, filelog, rev);
                    if (!lfs && rl.fullLength(rev) <= SMALL) {
                        try {
                            lines = LineStream.of(new java.io.ByteArrayInputStream(filelog.content(rev)), SigFileKind.HGSIGS);
                        } catch (RepoFormatException e) {
                            ready.add(unreadable(source));
                        }
                    } else {
                        lines = LineStream.of(out -> FilelogReads.copy(st, filelog, rev, SIGS, out), SigFileKind.HGSIGS);
                    }
                    return true;
                }
                if (!localDone) {
                    localDone = true;
                    Path file = st.repo().layout().hgDir().resolve("localsigs");
                    try {
                        localIn = new BufferedInputStream(Files.newInputStream(file), 1 << 16);
                    } catch (NoSuchFileException e) {
                        return false;
                    }
                    source = new SignatureEntry.Source(SigFileKind.LOCALSIGS, null);
                    lines = LineStream.of(localIn, SigFileKind.LOCALSIGS);
                    return true;
                }
                return false;
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        private void translate(SigLine l) {
            SignatureEntry.Source src = source;
            if (targetHex != null && !l.nodeField().equals(targetHex)) {
                return;
            }
            // When a line has several problems, follow the order Mercurial 7.2 reports them: too few fields, bad node field,
            // unknown node, hidden node, version, base64, empty signature. So with a 40-digit hex node field, the node lookup
            // comes before the version and base64 problems.
            SignatureEntry.Status bad = switch (l.state()) {
                case OK -> null;
                case UNKNOWN_VERSION -> SignatureEntry.Status.UNKNOWN_VERSION;
                case CENSORED -> SignatureEntry.Status.CENSORED;
                default -> SignatureEntry.Status.BAD_LINE;
            };
            boolean nodeUsable = l.signingText() != null && switch (l.state()) {
                case OK, UNKNOWN_VERSION, BAD_BASE64, EMPTY_SIGNATURE -> true;
                default -> false;
            };
            if (bad != null && !nodeUsable) {
                ready.add(new SignatureEntry(src, l.line(), l.nodeField(), -1, bad, null, null, null, null, l.signingText(),
                        l.signature()));
                return;
            }
            String node = l.nodeField().toLowerCase(java.util.Locale.ROOT);
            int rev = st.revlog().find(HEX.parseHex(node));
            if (rev < 0 || !includeSecret && st.phases()[rev] >= 2) {
                ready.add(new SignatureEntry(src, l.line(), node, -1, SignatureEntry.Status.UNKNOWN_NODE, null, null, null, null,
                        l.signingText(), l.signature()));
                return;
            }
            if (!showHidden && st.isHidden(rev)) {
                ready.add(new SignatureEntry(src, l.line(), node, rev, SignatureEntry.Status.HIDDEN, null, null, null, null,
                        l.signingText(), l.signature()));
                return;
            }
            if (bad != null) {
                ready.add(new SignatureEntry(src, l.line(), node, rev, bad, null, null, null, null, l.signingText(), l.signature()));
                return;
            }
            List<SigResult> results = verify(node, l);
            if (results.isEmpty()) {
                ready.add(new SignatureEntry(src, l.line(), node, rev, SignatureEntry.Status.BAD_LINE, null, null, null, null,
                        l.signingText(), l.signature()));
                return;
            }
            for (SigResult r : results) {
                ready.add(new SignatureEntry(src, l.line(), node, rev, map(r.status()), r.keyId(), r.fingerprint(), r.userId(),
                        r.signedAt(), l.signingText(), l.signature()));
            }
        }

        private List<SigResult> verify(String node, SigLine l) {
            String key = node + ' ' + digest(l.signature()); // a SHA-256 of the signature keeps the cache small; the raw bytes as key would fill the heap with long lines
            List<SigResult> r = cache.get(key);
            if (r == null) {
                r = SigVerifier.verify(keys, l.signature(), l.signingText(), now);
                if (cache.size() >= 4096) {
                    cache.clear();
                }
                cache.put(key, r);
            }
            return r;
        }

        private static String digest(byte[] data) {
            try {
                return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(data));
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public boolean hasNext() {
            advance();
            return !ready.isEmpty();
        }

        @Override
        public SignatureEntry next() {
            advance();
            if (ready.isEmpty()) {
                throw new NoSuchElementException();
            }
            return ready.poll();
        }

        @Override
        public void close() {
            closeLines();
            ready.clear();
            nextHead = heads.length;
            localDone = true;
        }
    }

    static SignatureEntry.Status map(SigStatus s) {
        return switch (s) {
            case GOOD -> SignatureEntry.Status.GOOD;
            case SIGEXPIRED -> SignatureEntry.Status.SIG_EXPIRED;
            case KEYEXPIRED -> SignatureEntry.Status.KEY_EXPIRED;
            case REVOKED -> SignatureEntry.Status.REVOKED;
            case BAD -> SignatureEntry.Status.BAD;
            case UNKNOWNKEY -> SignatureEntry.Status.UNKNOWN_KEY;
            case UNSUPPORTED -> SignatureEntry.Status.UNSUPPORTED;
        };
    }
}
