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

import io.github.search5.hg4j.internal.txn.Recovery;
import io.github.search5.hg4j.internal.common.ReplacementFiles;
import io.github.search5.hg4j.internal.changelog.Changelog;
import io.github.search5.hg4j.internal.compress.Bzip2OutputStream;
import io.github.search5.hg4j.internal.exchange.Bundle2Writer.Compression;
import io.github.search5.hg4j.internal.format.ChangesetCodec;
import io.github.search5.hg4j.internal.format.ChangesetData;
import io.github.search5.hg4j.internal.format.ManifestCodec;
import io.github.search5.hg4j.internal.format.ManifestEntry;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.store.StoreFiles;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import io.github.search5.hg4j.internal.txn.LockWait;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.IntFunction;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;

/**
 * Writes bundle files and streams. The selected changesets, plus the manifest revisions and file revisions they newly need, are
 * written as a changegroup; phase and cache parts are added on request. A parent outside the selection is assumed to be held by
 * the receiver. Nothing is written to the repository, and an unreadable revision makes the call fail instead of being dropped
 * silently.
 *
 * @apiNote A file is written to a temporary file in the destination folder and renamed into place; on failure the temporary
 *     file is removed and an existing destination file is left untouched. An empty selection creates no file.
 *
 * @implNote Deltas are computed in memory only for texts up to {@code SMALL} (8 MiB); larger texts are sent whole. Revision texts
 *     are kept in a small cache (24 MiB in total, 4 MiB per text) so that the delta chain is not rebuilt from the start and the
 *     writer still runs with a 256 MB heap. The set of newly needed file revisions is built first (one entry per path), then
 *     the changegroup is streamed in the order changelog, manifest, files by path bytes.
 */
public final class BundleMaker {
    /** Texts up to this size get their delta computed in memory; larger ones are streamed whole. */
    private static final int SMALL = 8 << 20;
    private static final byte[] NULL = new byte[20];
    private static final String ZERO_HEX = "0".repeat(40);
    /** Limits of the text cache: the total and the size of one text (small enough to run in a 256 MB heap). */
    private static final long CACHE_BYTES = 24L << 20;
    private static final int CACHE_TEXT = 4 << 20;
    /**
     * How long a stream waits for the repository lock when the caller does not know the repository settings (batch creation
     * without a repository): 600 seconds, the default of Mercurial's {@code ui.timeout}. Callers that know the repository pass
     * {@code min(ui.timeout, lockTimeout)} through {@link LockWait}.
     */
    private static final long DEFAULT_STREAM_LOCK_WAIT_MILLIS = 600_000;

    private BundleMaker() {}

    /**
     * Writes a bundle file with default settings.
     *
     * @see #make(RepoLayout, String, List, PhaseLookup, Path, java.util.function.UnaryOperator, LockWait, boolean, StreamClone.FilePolicy)
     */
    public static boolean make(RepoLayout layout, String requestedSpec, List<byte[]> nodes, PhaseLookup phases,
            Path target) throws IOException {
        return make(layout, requestedSpec, nodes, phases, target, o -> o);
    }

    /** Like {@link #make(RepoLayout, String, List, PhaseLookup, Path)} with a function that wraps the output (for cancellation and progress reports). */
    public static boolean make(RepoLayout layout, String requestedSpec, List<byte[]> nodes, PhaseLookup phases,
            Path target, java.util.function.UnaryOperator<OutputStream> wrap) throws IOException {
        return make(layout, requestedSpec, nodes, phases, target, wrap, false);
    }

    /** Like the overload with {@code wrap}, with {@code strictNodemap}: when true, every node lookup in the changelog and manifest checks the nodemap against the index. */
    public static boolean make(RepoLayout layout, String requestedSpec, List<byte[]> nodes, PhaseLookup phases,
            Path target, java.util.function.UnaryOperator<OutputStream> wrap, boolean strictNodemap) throws IOException {
        return make(layout, requestedSpec, nodes, phases, target, wrap, LockWait.plain(DEFAULT_STREAM_LOCK_WAIT_MILLIS),
                strictNodemap);
    }

    /** Like the overload with {@code wrap}, with {@code wait}: the wait time, the notice and the cancellation of the repository lock a stream holds. */
    public static boolean make(RepoLayout layout, String requestedSpec, List<byte[]> nodes, PhaseLookup phases,
            Path target, java.util.function.UnaryOperator<OutputStream> wrap, LockWait wait) throws IOException {
        return make(layout, requestedSpec, nodes, phases, target, wrap, wait, false);
    }

    /** Sets both {@code wait} and {@code strictNodemap}. */
    public static boolean make(RepoLayout layout, String requestedSpec, List<byte[]> nodes, PhaseLookup phases,
            Path target, java.util.function.UnaryOperator<OutputStream> wrap, LockWait wait, boolean strictNodemap)
            throws IOException {
        return make(layout, requestedSpec, nodes, phases, target, wrap, wait, strictNodemap, StreamClone.FilePolicy.DEFAULT);
    }

    /**
     * Writes a bundle file; this is the main overload, all others delegate to it.
     *
     * <p>The bytes go to a temporary file in the destination folder, which is renamed over the target only after the whole
     * bundle was written, so a failure never leaves a partial target and an existing target stays unchanged.
     *
     * @param layout the repository layout
     * @param requestedSpec the requested bundle specification text
     * @param nodes the changeset nodes to include, in revision order (ignored for a stream bundle, which sends the whole repository)
     * @param phases supplies the phases for the phase part
     * @param target the destination file
     * @param wrap wraps the output stream (cancellation, progress)
     * @param wait wait time, notice and cancellation of the repository lock a stream bundle holds
     * @param strictNodemap whether node lookups check the nodemap against the index
     * @param stream server settings for the stream format
     * @return {@code false}, writing nothing, for an empty selection; otherwise {@code true}
     * @throws BundleSpecException if the specification text is invalid or the repository cannot produce that kind of bundle
     *     (this happens before the file is created)
     * @throws IOException if a selected revision cannot be read, or on any other read or write failure
     * @implNote The temporary file is named by the same rule as the pull spool when the target is a {@code pull-recv-} file,
     *     so the marker that cleans the spool also cleans this file. Otherwise abandoned bundle temporaries in the folder are
     *     removed first (after a crash), a scratch file is created and it is discarded in {@code finally}. The move is atomic
     *     when the file system supports it, else a plain replacing move. An empty selection discards the temporary file and
     *     returns {@code false}. Heap use is bounded by the text caches of the internal {@code Maker} (24 MiB per cache, 4 MiB per text).
     */
    public static boolean make(RepoLayout layout, String requestedSpec, List<byte[]> nodes, PhaseLookup phases,
            Path target, java.util.function.UnaryOperator<OutputStream> wrap, LockWait wait, boolean strictNodemap,
            StreamClone.FilePolicy stream) throws IOException {
        return make(layout, requestedSpec, nodes, phases, target, wrap, wait, strictNodemap, stream, false);
    }

    /** Like the shorter overload; {@code markers} adds the obsolescence markers part (see {@link #write}). */
    public static boolean make(RepoLayout layout, String requestedSpec, List<byte[]> nodes, PhaseLookup phases,
            Path target, java.util.function.UnaryOperator<OutputStream> wrap, LockWait wait, boolean strictNodemap,
            StreamClone.FilePolicy stream, boolean markers) throws IOException {
        BundleSpec spec = BundleSpec.parse(requestedSpec, layout.has("generaldelta")).forRepository(layout.requirements());
        Path abs = target.toAbsolutePath();
        // when building into a pull's temporary receive file, keep that name so the same marker cleans it up
        String name = String.valueOf(abs.getFileName());
        boolean spool = name.startsWith("pull-recv-");
        Path tmp;
        if (spool) {
            tmp = ReplacementFiles.createFor(abs, abs.getParent(), name.substring(0, name.indexOf('.') + 1), ".tmp");
        } else {
            // after a crash the leftover is removed by the next creation in the same folder and by recover
            Recovery.removeAbandonedTemps(abs.getParent(), Recovery.BUNDLE_TEMP_PREFIX);
            tmp = Recovery.newScratch(abs.getParent(), Recovery.BUNDLE_TEMP_PREFIX, "bundle");
        }
        boolean ok = false;
        try {
            if (!spool) {
                ReplacementFiles.create(abs, tmp);
            }
            boolean written;
            try (OutputStream o = wrap.apply(new BufferedOutputStream(Files.newOutputStream(tmp), 1 << 16))) {
                written = write(layout, spec, nodes, phases, o, wait, strictNodemap, stream, markers);
            }
            if (!written) {
                return false;
            }
            try {
                Files.move(tmp, abs, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, abs, StandardCopyOption.REPLACE_EXISTING);
            }
            ok = true;
            return true;
        } finally {
            if (!spool) {
                Recovery.discardScratch(tmp); // after the move only the marker is left to discard
            } else if (!ok) {
                Files.deleteIfExists(tmp);
            }
        }
    }

    /**
     * Writes to a stream (for a getbundle response). Returns false and writes nothing for an empty selection.
     *
     * @see #write(RepoLayout, BundleSpec, List, PhaseLookup, OutputStream, LockWait, boolean, StreamClone.FilePolicy)
     */
    public static boolean write(RepoLayout layout, BundleSpec spec, List<byte[]> nodes, PhaseLookup phases,
            OutputStream out) throws IOException {
        return write(layout, spec, nodes, phases, out, LockWait.plain(DEFAULT_STREAM_LOCK_WAIT_MILLIS));
    }

    /** Like {@link #write(RepoLayout, BundleSpec, List, PhaseLookup, OutputStream)} with {@code wait}: the notice and cancellation of the repository lock a stream holds. */
    public static boolean write(RepoLayout layout, BundleSpec spec, List<byte[]> nodes, PhaseLookup phases,
            OutputStream out, LockWait wait) throws IOException {
        return write(layout, spec, nodes, phases, out, wait, false);
    }

    /** Like the overload with {@code wait}, with {@code strictNodemap} as in {@link #make(RepoLayout, String, List, PhaseLookup, Path, java.util.function.UnaryOperator, boolean)}. */
    public static boolean write(RepoLayout layout, BundleSpec spec, List<byte[]> nodes, PhaseLookup phases,
            OutputStream out, LockWait wait, boolean strictNodemap) throws IOException {
        return write(layout, spec, nodes, phases, out, wait, strictNodemap, StreamClone.FilePolicy.DEFAULT);
    }

    /**
     * Writes a bundle to a stream; this is the main overload of {@code write}.
     *
     * @param layout the repository layout
     * @param spec the parsed bundle specification
     * @param nodes the changeset nodes to include (ignored for a stream bundle)
     * @param phases supplies the phases for the phase parts
     * @param out the destination; it is flushed or finished but not closed here
     * @param wait wait time, notice and cancellation of the repository lock a stream bundle holds
     * @param strictNodemap whether node lookups check the nodemap against the index
     * @param stream server settings for the stream format
     * @return {@code false}, writing nothing, for an empty selection; otherwise {@code true}
     * @throws IOException if a node is unknown, a revision cannot be read, or writing fails
     * @throws BundleSpecException for a stream bundle that cannot be produced (secret changesets, markers, hidden phases)
     * @implNote A stream bundle ignores the selection and is never "empty". All other bundles open the changelog and manifest
     *     once, resolve the selection to revision numbers in a sorted set and write in the fixed order changelog, manifest,
     *     files. Failures while writing bundle2 leave no end marker, so the receiver sees a truncated bundle instead of a
     *     complete one.
     */
    public static boolean write(RepoLayout layout, BundleSpec spec, List<byte[]> nodes, PhaseLookup phases,
            OutputStream out, LockWait wait, boolean strictNodemap, StreamClone.FilePolicy stream) throws IOException {
        return write(layout, spec, nodes, phases, out, wait, strictNodemap, stream, false);
    }

    /**
     * Like the shorter overload; with {@code markers} a bundle2 file also carries the obsolescence markers relevant to the
     * selection as a mandatory {@code OBSMARKERS} part in format version 1, after the cache parts and before the phases.
     */
    public static boolean write(RepoLayout layout, BundleSpec spec, List<byte[]> nodes, PhaseLookup phases,
            OutputStream out, LockWait wait, boolean strictNodemap, StreamClone.FilePolicy stream, boolean markers)
            throws IOException {
        if (spec.stream()) {
            // a stream bundle sends the whole repository (the selection is not used); the secret and marker checks run under the lock that fixes the file list
            openChecked(layout, "00changelog", strictNodemap);
            StreamClone.writeBundle(layout, spec.compression(), out, wait, stream);
            return true;
        }
        Revlog cl = openChecked(layout, "00changelog", strictNodemap);
        TreeSet<Integer> selected = new TreeSet<>();
        for (byte[] n : nodes) {
            int r = cl.find(n);
            if (r < 0) {
                throw new IOException("unknown changeset in the selection");
            }
            selected.add(r);
        }
        if (selected.isEmpty()) {
            return false;
        }
        Revlog mf = openChecked(layout, "00manifest", strictNodemap);
        try (Maker m = new Maker(layout, cl, mf, selected, phases)) {
            if (spec.bundle1()) {
                m.writeBundle1(spec.compression(), out);
            } else {
                m.writeBundle2(spec, out, markers);
            }
        }
        return true;
    }

    /** Writer of the parts added after the changegroup in a getbundle response (BOOKMARKS, LISTKEYS, PHASE-HEADS and so on). */
    @FunctionalInterface
    public interface ExtraParts {
        /** Writes the extra parts into {@code w}; a failure aborts the whole response. */
        void write(Bundle2Writer w) throws IOException;
    }

    /** Opens the changelog or manifest and, in strict mode, installs the nodemap check (same rule as {@code RepoState}). */
    private static Revlog openChecked(RepoLayout layout, String name, boolean strictNodemap) throws IOException {
        Revlog rl = Revlog.openForRead(layout.storeDir().resolve(name + ".i"), layout.storeDir().resolve(name + ".d"),
                layout.storeDir().resolve("journal"));
        if (strictNodemap) {
            Revlog.NodeCheck check = io.github.search5.hg4j.internal.nodemap.PersistentNodemap.strictCheck(layout, name, rl);
            if (check != null) {
                rl.setNodeCheck(check);
            }
        }
        return rl;
    }

    /**
     * Opens the changelog and manifest and resolves the node list to a revision set.
     *
     * @throws IOException if a node is not in the changelog
     */
    private static Maker selection(RepoLayout layout, List<byte[]> nodes, PhaseLookup phases, boolean strictNodemap)
            throws IOException {
        Revlog cl = openChecked(layout, "00changelog", strictNodemap);
        TreeSet<Integer> selected = new TreeSet<>();
        for (byte[] n : nodes) {
            int r = cl.find(n);
            if (r < 0) {
                throw new IOException("unknown changeset in the selection");
            }
            selected.add(r);
        }
        Revlog mf = openChecked(layout, "00manifest", strictNodemap);
        return new Maker(layout, cl, mf, selected, phases);
    }

    /** Streams a changegroup 01 without a header (the answer to a client that does not know bundle2). An empty selection gives three empty groups. */
    public static void writeChangegroup01(RepoLayout layout, List<byte[]> nodes, PhaseLookup phases, OutputStream out)
            throws IOException {
        writeChangegroup01(layout, nodes, phases, out, false);
    }

    /** Same as above; if {@code strictNodemap} is true, the nodemap is checked against the index. */
    public static void writeChangegroup01(RepoLayout layout, List<byte[]> nodes, PhaseLookup phases, OutputStream out,
            boolean strictNodemap) throws IOException {
        try (Maker m = selection(layout, nodes, phases, strictNodemap)) {
            ChangegroupWriter w = new ChangegroupWriter(out, 1);
            m.changegroup(w, 1);
            w.finish();
        }
        out.flush();
    }

    /**
     * Streams the bundle2 answer of a getbundle request, uncompressed: the parts added by {@code first} (STREAM2), then, if the
     * selection is not empty and {@code cgVersion} is not 0, a CHANGEGROUP part (without a version parameter, as version 01, when
     * {@code versionParam} is false), then the parts added by {@code extra}.
     * If writing fails, an interrupt {@code error:abort} part is emitted and the exception is thrown without an end marker.
     *
     * @implNote Compression is always none. The CHANGEGROUP part is deliberately left open when writing fails: closing it would
     *     end its payload normally and the {@code error:abort} could no longer interrupt it. {@link Bundle2Writer#failAfter}
     *     adds a failure of the abort itself to the original exception as suppressed.
     */
    public static void writeGetbundle(RepoLayout layout, List<byte[]> nodes, PhaseLookup phases, int cgVersion,
            boolean versionParam, ExtraParts first, ExtraParts extra, OutputStream out) throws IOException {
        writeGetbundle(layout, nodes, phases, cgVersion, versionParam, first, extra, out, false);
    }

    /** Same as above; if {@code strictNodemap} is true, the nodemap is checked against the index. */
    public static void writeGetbundle(RepoLayout layout, List<byte[]> nodes, PhaseLookup phases, int cgVersion,
            boolean versionParam, ExtraParts first, ExtraParts extra, OutputStream out, boolean strictNodemap)
            throws IOException {
        try (Maker m = selection(layout, nodes, phases, strictNodemap)) {
            writeGetbundle(m, cgVersion, versionParam, first, extra, out);
        }
    }

    private static void writeGetbundle(Maker m, int cgVersion, boolean versionParam, ExtraParts first, ExtraParts extra,
            OutputStream out) throws IOException {
        try (Bundle2Writer w = Bundle2Writer.create(out, Compression.NONE)) {
            try {
                first.write(w);
                if (cgVersion != 0 && !m.selected.isEmpty()) {
                    List<PartParam> ps = new ArrayList<>();
                    if (versionParam) {
                        ps.add(PartParam.mandatory("version", String.format("%02d", cgVersion)));
                    }
                    ps.add(PartParam.advisory("nbchanges", Integer.toString(m.selected.size())));
                    // on failure the part is not closed: closing would end the payload normally, and the error could no longer interrupt it
                    OutputStream p = w.beginPart("CHANGEGROUP", ps);
                    ChangegroupWriter cg = new ChangegroupWriter(p, cgVersion);
                    m.changegroup(cg, cgVersion);
                    cg.finish();
                    p.close();
                }
                extra.write(w);
                w.finish();
            } catch (IOException | RuntimeException e) {
                w.failAfter(e, "unexpected error: response failed");
                throw e;
            }
        }
    }

    /**
     * Content of the PHASE-HEADS part written by {@link #writeGetbundle} (per phase, the heads of the selection).
     *
     * @implNote Within one phase the heads are in node byte order, which is the order a getbundle answer uses (a bundle file
     *     uses revision order).
     */
    public static byte[] phaseHeads(RepoLayout layout, List<byte[]> nodes, PhaseLookup phases) throws IOException {
        return phaseHeads(layout, nodes, phases, false);
    }

    /** Same as above; if {@code strictNodemap} is true, the nodemap is checked against the index. */
    public static byte[] phaseHeads(RepoLayout layout, List<byte[]> nodes, PhaseLookup phases, boolean strictNodemap)
            throws IOException {
        try (Maker m = selection(layout, nodes, phases, strictNodemap)) {
            return m.phaseHeads(false);
        }
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) {
            sb.append(Character.forDigit((x >> 4) & 15, 16)).append(Character.forDigit(x & 15, 16));
        }
        return sb.toString();
    }

    private static byte[] unhex(String s) {
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) {
            b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        }
        return b;
    }

    /**
     * Holds the selection and the caches for one bundle.
     *
     * @implNote Not thread safe. Two {@link Revlog.TextCache}s (changelog, manifest) keep texts read in order so delta chains are
     *     not resolved from the start again, and a six-entry LRU map keeps parsed manifests. It must be closed to release the
     *     caches.
     */
    private static final class Maker implements AutoCloseable {
        private final RepoLayout layout;
        private final Revlog cl;
        private final Revlog mf;
        private final TreeSet<Integer> selected;
        private final PhaseLookup phases;
        private final Map<String, Map<String, String>> manifestCache = new LinkedHashMap<>() {
            private static final long serialVersionUID = 1L;

            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Map<String, String>> e) {
                return size() > 6;
            }
        };

        /** Text cache for changelog and manifest: reads go in order so the delta chain is not resolved from the start again. */
        private final Revlog.TextCache clCache = new Revlog.TextCache(CACHE_BYTES, CACHE_TEXT);
        private final Revlog.TextCache mfCache = new Revlog.TextCache(CACHE_BYTES, CACHE_TEXT);

        @Override
        public void close() throws IOException {
            clCache.close();
            mfCache.close();
        }

        Maker(RepoLayout layout, Revlog cl, Revlog mf, TreeSet<Integer> selected, PhaseLookup phases) {
            this.layout = layout;
            this.cl = cl;
            this.mf = mf;
            this.selected = selected;
            this.phases = phases;
        }

        // ---- outer framing ----

        /**
         * Writes an HG10 file: header, then one compressed changegroup 01.
         *
         * @throws BundleSpecException for zstd, which v1 cannot carry
         * @implNote For bzip2 only {@code HG10} is written because the {@code BZ} that opens the bzip2 stream is itself the
         *     compression name.
         */
        void writeBundle1(Compression c, OutputStream out) throws IOException {
            switch (c) {
                case NONE -> {
                    out.write("HG10UN".getBytes(StandardCharsets.ISO_8859_1));
                    ChangegroupWriter w = new ChangegroupWriter(out, 1);
                    changegroup(w, 1);
                    w.finish();
                }
                case GZIP -> {
                    out.write("HG10GZ".getBytes(StandardCharsets.ISO_8859_1));
                    DeflaterOutputStream z = new DeflaterOutputStream(out, new Deflater(), 1 << 15);
                    ChangegroupWriter w = new ChangegroupWriter(z, 1);
                    changegroup(w, 1);
                    w.finish();
                    z.finish();
                }
                case BZIP2 -> {
                    out.write("HG10".getBytes(StandardCharsets.ISO_8859_1)); // the "BZ" of the following bzip2 stream is the compression name
                    Bzip2OutputStream z = new Bzip2OutputStream(out, 9);
                    ChangegroupWriter w = new ChangegroupWriter(z, 1);
                    changegroup(w, 1);
                    w.finish();
                    z.finish();
                }
                default -> throw new BundleSpecException("compression engine zstd is not supported on v1 bundles");
            }
            out.flush();
        }

        /**
         * Writes an HG20 bundle: CHANGEGROUP, then {@code hgtagsfnodes}, {@code cache:rev-branch-cache} and {@code PHASE-HEADS}
         * as the specification asks.
         *
         * @implNote Order is fixed. {@code targetphase=2} is added only when phases are written and a selected changeset is
         *     secret. If writing fails, the CHANGEGROUP part is not closed and {@code finish} is not reached, so the
         *     {@code finally} close writes no end marker and the file reads as truncated. Phase heads here are in revision order.
         */
        void writeBundle2(BundleSpec spec, OutputStream out, boolean markers) throws IOException {
            Bundle2Writer w = Bundle2Writer.create(out, spec.compression());
            try {
                if (spec.changegroup()) {
                    int version = spec.changegroupVersion();
                    List<PartParam> ps = new ArrayList<>();
                    ps.add(PartParam.mandatory("version", String.format("%02d", version)));
                    ps.add(PartParam.advisory("nbchanges", Integer.toString(selected.size())));
                    if (spec.phases() && hasSecret()) {
                        ps.add(PartParam.advisory("targetphase", "2"));
                    }
                    // on failure the part is not closed: closing would make the payload look as if it ended normally
                    OutputStream p = w.beginPart("CHANGEGROUP", ps);
                    ChangegroupWriter cg = new ChangegroupWriter(p, version);
                    changegroup(cg, version);
                    cg.finish();
                    p.close();
                }
                if (spec.tagsfnodescache()) {
                    byte[] fn = tagsFnodes(spec.changegroup());
                    if (fn != null) {
                        w.writePart("hgtagsfnodes", List.of(), fn);
                    }
                }
                if (spec.revbranchcache()) {
                    w.writePart("cache:rev-branch-cache", List.of(), branchCache());
                }
                if (markers) {
                    byte[] all = new byte[cl.count()];
                    java.util.BitSet a = new java.util.BitSet();
                    for (int r = 0; r < all.length; r++) {
                        all[r] = (byte) phases.phase(cl.node(r));
                    }
                    for (int r : selected) {
                        a.set(r);
                    }
                    ObsPart.write(w, layout.storeDir().resolve("obsstore"), cl, all, a, 1);
                }
                if (spec.phases()) {
                    w.writePart("PHASE-HEADS", List.of(), phaseHeads(true));
                }
                w.finish();
            } finally {
                w.close(); // if finish did not complete, no end marker is written
            }
        }

        // ---- shape of the selection ----

        /** Returns whether any selected changeset is secret (phase 2). */

        private boolean hasSecret() throws IOException {
            for (int r : selected) {
                if (phases.phase(cl.node(r)) == 2) {
                    return true;
                }
            }
            return false;
        }

        /** Revisions in the selection that have no child inside the selection. */
        private List<Integer> selectionHeads() {
            Set<Integer> hasChild = new HashSet<>();
            for (int r : selected) {
                int a = cl.p1(r);
                int b = cl.p2(r);
                if (a >= 0 && selected.contains(a)) {
                    hasChild.add(a);
                }
                if (b >= 0 && selected.contains(b)) {
                    hasChild.add(b);
                }
            }
            List<Integer> heads = new ArrayList<>();
            for (int r : selected) {
                if (!hasChild.contains(r)) {
                    heads.add(r);
                }
            }
            return heads;
        }

        /**
         * PHASE-HEADS: among the changesets of each phase, those that have no child of the same phase (child within the selection).
         *
         * @param byRevision {@code true} for revision order (bundle file), {@code false} for node byte order (getbundle)
         */
        private byte[] phaseHeads(boolean byRevision) throws IOException {
            Map<Integer, Integer> ph = new HashMap<>();
            for (int r : selected) {
                ph.put(r, phases.phase(cl.node(r)));
            }
            Set<Integer> hasSameChild = new HashSet<>();
            for (int r : selected) {
                for (int p : new int[] {cl.p1(r), cl.p2(r)}) {
                    if (p >= 0 && selected.contains(p) && ph.get(p).equals(ph.get(r))) {
                        hasSameChild.add(p);
                    }
                }
            }
            List<PartPayloads.PhaseHead> out = new ArrayList<>();
            for (int phase = 0; phase <= 2; phase++) {
                // order within one phase differs between the two paths, as Mercurial 7.2 writes it: a bundle file uses revision
                // number order (as `hg bundle`), a getbundle answer uses node byte order
                List<Integer> heads = new ArrayList<>();
                for (int r : selected) {
                    if (ph.get(r) == phase && !hasSameChild.contains(r)) {
                        heads.add(r);
                    }
                }
                heads.sort(byRevision ? null : (x, y) -> java.util.Arrays.compareUnsigned(cl.node(x), cl.node(y)));
                for (int r : heads) {
                    out.add(new PartPayloads.PhaseHead(phase, cl.node(r)));
                }
            }
            return PartPayloads.encodePhases(out);
        }

        /**
         * hgtagsfnodes. Mercurial writes, for each head held in its own cache file, the pair (changeset node, filelog node of
         * .hgtags). That cache is filled for every head of the repository (observed with Mercurial 7.2: after {@code hg tags}
         * the cache holds repository heads only, and the fnode of a head without .hgtags is null). This server does not read the
         * cache: if the repository has a .hgtags, the heads of the selection that are also repository heads are written. The
         * part is absent if the repository never had a .hgtags or no such head exists. With a changegroup in the bundle the pairs
         * come in ascending order of the changeset node bytes, not in revision order; without a changegroup (spec option
         * {@code changegroup=false}) they come in revision order (both observed with Mercurial 7.2: {@code hg bundle} and
         * {@code getbundle} answers, on a repository whose revision order differs from its node order). Readers drop the part.
         *
         * @param withChangegroup {@code true} when a changegroup part is present: node order; otherwise revision order
         * @return the encoded part, or {@code null} when the part is not written
         * @implNote The repository heads are found by scanning every changelog revision once and dropping each parent, which is
         *     linear in the repository size and holds one set of revision numbers on the heap.
         */
        private byte[] tagsFnodes(boolean withChangegroup) throws IOException {
            byte[] idx = StoreFiles.filelogIndex(layout, ".hgtags".getBytes(StandardCharsets.ISO_8859_1));
            if (!java.nio.file.Files.exists(StoreFiles.resolve(layout, idx))) {
                return null;
            }
            Set<Integer> repoHeads = new HashSet<>();
            for (int r = 0; r < cl.count(); r++) {
                repoHeads.add(r);
            }
            for (int r = 0; r < cl.count(); r++) {
                repoHeads.remove(cl.p1(r));
                repoHeads.remove(cl.p2(r));
            }
            List<Integer> heads = new ArrayList<>();
            for (int r : selectionHeads()) {
                if (repoHeads.contains(r)) {
                    heads.add(r);
                }
            }
            // node byte order with a changegroup, revision order without one, as Mercurial 7.2 writes it (see the method comment)
            heads.sort(withChangegroup ? (x, y) -> java.util.Arrays.compareUnsigned(cl.node(x), cl.node(y)) : java.util.Comparator.naturalOrder());
            if (heads.isEmpty()) {
                return null;
            }
            List<PartPayloads.Fnode> out = new ArrayList<>();
            for (int r : heads) {
                String fnode = manifestOf(r).get(".hgtags");
                out.add(new PartPayloads.Fnode(cl.node(r), fnode == null ? NULL : unhex(fnode)));
            }
            return PartPayloads.encodeFnodes(out);
        }

        /**
         * cache:rev-branch-cache: per branch, (open changesets, closed changesets).
         *
         * @implNote Branches and node hex strings are sorted by their strings, so the output is deterministic. Every selected
         *     changelog text is parsed once.
         */
        private byte[] branchCache() throws IOException {
            TreeMap<String, TreeSet<String>> open = new TreeMap<>();
            TreeMap<String, TreeSet<String>> closed = new TreeMap<>();
            for (int r : selected) {
                ChangesetData d = ChangesetCodec.parse(cl.rawText(r));
                String name = new String(Changelog.branchOf(d).getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
                open.computeIfAbsent(name, k -> new TreeSet<>());
                closed.computeIfAbsent(name, k -> new TreeSet<>());
                (Changelog.closes(d) ? closed : open).get(name).add(hex(cl.node(r)));
            }
            List<PartPayloads.BranchEntry> out = new ArrayList<>();
            for (String name : open.keySet()) {
                List<byte[]> op = new ArrayList<>();
                List<byte[]> cs = new ArrayList<>();
                open.get(name).forEach(h -> op.add(unhex(h)));
                closed.get(name).forEach(h -> cs.add(unhex(h)));
                out.add(new PartPayloads.BranchEntry(name.getBytes(StandardCharsets.ISO_8859_1), op, cs));
            }
            return PartPayloads.encodeBranches(out);
        }

        // ---- manifest ----

        /** The manifest of a changeset as path -> filelog node (hex). */
        private Map<String, String> manifestOf(int csRev) throws IOException {
            return manifestByNode(manifestHexOf(csRev));
        }

        /** Reads only the first line of a changeset text (the 40-digit manifest node in hex). If the first line is not of that form, the whole text is parsed. */
        private String manifestHexOf(int csRev) throws IOException {
            byte[] t = cl.rawTextCached(csRev, clCache);
            if (t.length > 40 && t[40] == '\n') {
                boolean hexOk = true;
                for (int i = 0; i < 40 && hexOk; i++) {
                    int c = t[i];
                    hexOk = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
                }
                if (hexOk) {
                    return new String(t, 0, 40, StandardCharsets.ISO_8859_1);
                }
            }
            return ChangesetCodec.parse(t).manifest();
        }

        /** Manifest revision number of a changeset: -1 for a revision without manifest (null node); fails if the manifest is not in the repository. */
        private int manifestRevOf(int csRev) throws IOException {
            String hex = manifestHexOf(csRev);
            if (hex.equals(ZERO_HEX)) {
                return -1;
            }
            int r = mf.find(unhex(hex));
            if (r < 0) {
                throw new IOException("manifest revision is missing from the repository");
            }
            return r;
        }

        /** Returns the raw manifest text through the manifest cache. */
        private byte[] manifestText(int mfRev) throws IOException {
            return mf.rawTextCached(mfRev, mfCache);
        }

        /** Returns the manifest with the given hex node as path to node hex, from the six-entry cache when possible; the null node gives an empty map. */
        private Map<String, String> manifestByNode(String manifestHex) throws IOException {
            Map<String, String> m = manifestCache.get(manifestHex);
            if (m != null) {
                return m;
            }
            if (manifestHex.equals(ZERO_HEX)) {
                return Map.of();
            }
            int r = mf.find(unhex(manifestHex));
            if (r < 0) {
                throw new IOException("manifest revision is missing from the repository");
            }
            Map<String, String> out = parseMap(manifestText(r));
            manifestCache.put(manifestHex, out);
            return out;
        }

        /** Parses a manifest text into path (ISO-8859-1) to node hex. */
        private static Map<String, String> parseMap(byte[] text) throws IOException {
            Map<String, String> out = new HashMap<>();
            for (ManifestEntry e : ManifestCodec.parse(text)) {
                out.put(new String(e.path(), StandardCharsets.ISO_8859_1), e.node());
            }
            return out;
        }

        /**
         * For each selected changeset, collects the entries that were not in either parent's manifest (node differs from both), as
         * path -> (node -> first needing changeset). Revisions are read in revision order; each manifest text is obtained by applying
         * only the stored delta on top of the previous text (kept in the cache), and entries that differ from the parent are found by
         * looking at the changed lines of the stored delta alone (no full parse). If the stored delta is not based on the parent
         * manifest or does not fall on line boundaries, both texts are parsed and compared (same result).
         */
        private TreeMap<String, Needs> neededFiles() throws IOException {
            TreeMap<String, Needs> needed = new TreeMap<>();
            for (int r : selected) {
                int mr = manifestRevOf(r);
                if (mr < 0) {
                    continue;
                }
                int p1 = cl.p1(r);
                int p2 = cl.p2(r);
                int mr1 = p1 >= 0 ? manifestRevOf(p1) : -1;
                int mr2 = p2 >= 0 ? manifestRevOf(p2) : -1;
                if (mr == mr1 || mr == mr2) {
                    continue; // same manifest revision as the parent: nothing is newly needed
                }
                List<String[]> changed = changedAgainst(mr, mr1);
                if (mr2 >= 0 && !changed.isEmpty()) {
                    Map<String, String> b = parseMap(manifestText(mr2));
                    changed.removeIf(c -> c[1].equals(b.get(c[0])));
                }
                for (String[] c : changed) {
                    needed.computeIfAbsent(c[0], k -> new Needs()).add(unhex(c[1]), r);
                }
            }
            return needed;
        }

        /** Entries of {@code mfRev} whose node differs from the entry with the same path in {@code baseRev} (-1 means the empty manifest), as a list of {path, node}. */
        private List<String[]> changedAgainst(int mfRev, int baseRev) throws IOException {
            byte[] mine = manifestText(mfRev);
            if (baseRev >= 0 && mf.deltaParent(mfRev) == baseRev) {
                byte[] delta = mf.storedDeltaCached(mfRev, mfCache);
                if (delta != null) {
                    List<String[]> fast = changedByDelta(manifestText(baseRev), delta);
                    if (fast != null) {
                        return fast;
                    }
                }
            }
            Map<String, String> base = baseRev < 0 ? Map.of() : parseMap(manifestText(baseRev));
            List<String[]> out = new ArrayList<>();
            for (ManifestEntry e : ManifestCodec.parse(mine)) {
                String path = new String(e.path(), StandardCharsets.ISO_8859_1);
                if (!e.node().equals(base.get(path))) {
                    out.add(new String[] {path, e.node()});
                }
            }
            return out;
        }

        /**
         * Looks only at the lines changed by applying {@code delta} to the base text {@code old}. A list is returned only when all
         * delta fragments fall on line boundaries, so that lines outside the fragments are known to equal the base; otherwise null
         * (the caller compares in full).
         */
        private static List<String[]> changedByDelta(byte[] old, byte[] delta) {
            List<String[]> out = new ArrayList<>();
            long prevEnd = 0;
            int p = 0;
            while (p < delta.length) {
                if (delta.length - p < 12) {
                    return null;
                }
                long start = u32(delta, p);
                long end = u32(delta, p + 4);
                long len = u32(delta, p + 8);
                if (start < prevEnd || end < start || end > old.length || len > delta.length - p - 12) {
                    return null;
                }
                int s = (int) start;
                int e = (int) end;
                int dataAt = p + 12;
                int dataEnd = dataAt + (int) len;
                boolean aligned = (s == 0 || old[s - 1] == '\n') && (e == 0 || old[e - 1] == '\n')
                        && (len == 0 || delta[dataEnd - 1] == '\n');
                if (!aligned) {
                    return null;
                }
                if (len > 0) {
                    Map<String, String> oldLines = e > s ? lineMap(old, s, e) : Map.of();
                    if (oldLines == null) {
                        return null;
                    }
                    int q = dataAt;
                    while (q < dataEnd) {
                        int nl = q;
                        while (nl < dataEnd && delta[nl] != '\n') {
                            nl++;
                        }
                        int nul = q;
                        while (nul < nl && delta[nul] != 0) {
                            nul++;
                        }
                        if (nul == nl || nl - nul - 1 < 40) {
                            return null; // broken line: the full parse reports the error
                        }
                        String path = new String(delta, q, nul - q, StandardCharsets.ISO_8859_1);
                        String node = new String(delta, nul + 1, 40, StandardCharsets.ISO_8859_1);
                        if (!node.equals(oldLines.get(path))) {
                            out.add(new String[] {path, node});
                        }
                        q = nl + 1;
                    }
                }
                prevEnd = end;
                p = dataEnd;
            }
            return out;
        }

        /** Lines of {@code text[s, e)} as path -> node; null if a line is broken. */
        private static Map<String, String> lineMap(byte[] text, int s, int e) {
            Map<String, String> m = new HashMap<>();
            int q = s;
            while (q < e) {
                int nl = q;
                while (nl < e && text[nl] != '\n') {
                    nl++;
                }
                int nul = q;
                while (nul < nl && text[nul] != 0) {
                    nul++;
                }
                if (nul == nl || nl - nul - 1 < 40) {
                    return null;
                }
                m.put(new String(text, q, nul - q, StandardCharsets.ISO_8859_1),
                        new String(text, nul + 1, 40, StandardCharsets.ISO_8859_1));
                q = nl + 1;
            }
            return m;
        }

        private static long u32(byte[] b, int p) {
            return ((b[p] & 0xffL) << 24) | ((b[p + 1] & 0xffL) << 16) | ((b[p + 2] & 0xffL) << 8) | (b[p + 3] & 0xffL);
        }

        // ---- changegroup ----

        /**
         * Writes the three kinds of sections of a changegroup.
         *
         * @implNote Changelog revisions go in revision order. Manifest revisions are those used by the selected changesets, each
         *     linked to the first selected changeset that uses it and ordered by that link, then by revision. File sections
         *     are in path byte order, each with the file revisions newly needed (see {@code neededFiles}). The changelog and each file
         *     section use a fresh text cache closed after the section; the manifest uses the shared manifest cache. A missing manifest or file revision fails the whole write with
         *     an {@code IOException}, not a partial bundle.
         */
        void changegroup(ChangegroupWriter w, int version) throws IOException {
            // changelog: in revision order
            w.startSegment(new Segment(Segment.Kind.CHANGELOG, new byte[0]));
            try (Revlog.TextCache gc = new Revlog.TextCache(CACHE_BYTES, CACHE_TEXT)) {
                new Group(cl, version, w, r -> cl.node(r), gc).emit(new ArrayList<>(selected));
            }
            // manifest: every manifest revision used by the selected changesets; the linknode is the first selected changeset that uses it
            Map<Integer, Integer> mfLink = new LinkedHashMap<>();
            for (int r : selected) {
                int mr = manifestRevOf(r);
                if (mr < 0) {
                    continue;
                }
                mfLink.putIfAbsent(mr, r);
            }
            List<Integer> mfRevs = new ArrayList<>(mfLink.keySet());
            mfRevs.sort((a, b) -> !mfLink.get(a).equals(mfLink.get(b)) ? Integer.compare(mfLink.get(a), mfLink.get(b))
                    : Integer.compare(a, b));
            w.startSegment(new Segment(Segment.Kind.MANIFEST, new byte[0]));
            new Group(mf, version, w, r -> cl.node(mfLink.get(r)), mfCache).emit(mfRevs);
            // files: in path byte order; only entries absent from the parents' manifests (differing from both) are newly needed, and the linknode is the first needing selected changeset
            TreeMap<String, Needs> needed = neededFiles();
            for (Map.Entry<String, Needs> e : needed.entrySet()) {
                byte[] path = e.getKey().getBytes(StandardCharsets.ISO_8859_1);
                byte[] idx = StoreFiles.filelogIndex(layout, path);
                Revlog fl = Revlog.openForRead(StoreFiles.resolve(layout, idx),
                        StoreFiles.resolve(layout, StoreFiles.filelogData(layout, path)), layout.storeDir().resolve("journal"));
                Map<Integer, Integer> link = new HashMap<>();
                Needs nd = e.getValue();
                for (int i = 0; i < nd.count; i++) {
                    int fr = fl.find(nd.node(i));
                    if (fr < 0) {
                        throw new IOException("file revision is missing from the repository");
                    }
                    link.putIfAbsent(fr, nd.link(i)); // collected in revision order, so the first needing changeset wins
                }
                List<Integer> revs = new ArrayList<>(link.keySet());
                revs.sort((x, y) -> !link.get(x).equals(link.get(y)) ? Integer.compare(link.get(x), link.get(y))
                        : Integer.compare(x, y));
                w.startSegment(new Segment(Segment.Kind.FILE, path));
                try (Revlog.TextCache gc = new Revlog.TextCache(CACHE_BYTES, CACHE_TEXT)) {
                    new Group(fl, version, w, r -> cl.node(link.get(r)), gc).emit(revs);
                }
            }
        }
    }

    /** Collects, for one path, the newly needed filelog nodes (20-byte binary) and the revision number of the changeset that first needed each; a small compact container. */
    private static final class Needs {
        // chunk sizes 8, 32, then fixed 256: doubling would waste up to half per file in repositories with many revisions (over 100 MB at six million file revisions) and raise the heap floor
        private static final int FIRST = 8;
        private static final int SECOND = 32;
        private static final int FIXED = 256;
        private byte[][] nodeChunks = new byte[2][];
        private int[][] linkChunks = new int[2][];
        int count;

        /** Appends a node and the changeset that first needed it, growing by fixed chunks. */
        void add(byte[] node, int link) {
            int c;
            int o;
            if (count < FIRST) {
                c = 0;
                o = count;
            } else if (count < FIRST + SECOND) {
                c = 1;
                o = count - FIRST;
            } else {
                c = 2 + (count - FIRST - SECOND) / FIXED;
                o = (count - FIRST - SECOND) % FIXED;
            }
            if (c >= nodeChunks.length) {
                nodeChunks = java.util.Arrays.copyOf(nodeChunks, c + 8);
                linkChunks = java.util.Arrays.copyOf(linkChunks, c + 8);
            }
            if (nodeChunks[c] == null) {
                int size = c == 0 ? FIRST : c == 1 ? SECOND : FIXED;
                nodeChunks[c] = new byte[size * 20];
                linkChunks[c] = new int[size];
            }
            System.arraycopy(node, 0, nodeChunks[c], o * 20, 20);
            linkChunks[c][o] = link;
            count++;
        }

        private int chunkOf(int i) {
            return i < FIRST ? 0 : i < FIRST + SECOND ? 1 : 2 + (i - FIRST - SECOND) / FIXED;
        }

        private int offsetOf(int i) {
            return i < FIRST ? i : i < FIRST + SECOND ? i - FIRST : (i - FIRST - SECOND) % FIXED;
        }

        /** Returns a copy of the i-th node. */
        byte[] node(int i) {
            int o = offsetOf(i);
            return java.util.Arrays.copyOfRange(nodeChunks[chunkOf(i)], o * 20, o * 20 + 20);
        }

        /** Returns the revision of the changeset that first needed the i-th node. */
        int link(int i) {
            return linkChunks[chunkOf(i)][offsetOf(i)];
        }
    }

    /**
     * Writes one delta group: chooses the base for each revision and builds the delta.
     *
     * @implNote Version 01 fixes the base to the previous entry of the group (the first entry uses p1); versions 02 and 03 carry
     *     an explicit base. A stored delta is reused when its parent is a legal base; a revision with flags, or whose possible
     *     base has flags, is sent as full text because the receiver cannot resolve it from stored data. Deltas are computed in
     *     memory only when both texts are at most {@code SMALL}; larger texts are streamed whole as one fragment.
     */
    private static final class Group {
        private final Revlog rl;
        private final int version;
        private final ChangegroupWriter w;
        private final IntFunction<byte[]> linkNode;
        private final Revlog.TextCache cache;

        Group(Revlog rl, int version, ChangegroupWriter w, IntFunction<byte[]> linkNode, Revlog.TextCache cache) {
            this.cache = cache;
            this.rl = rl;
            this.version = version;
            this.w = w;
            this.linkNode = linkNode;
        }

        private byte[] nodeOf(int rev) {
            return rev < 0 ? NULL : rl.node(rev);
        }

        /** Emits the revisions in the given order; later entries may use earlier emitted ones as delta base. */
        void emit(List<Integer> revs) throws IOException {
            Set<Integer> emitted = new HashSet<>();
            int prev = -1;
            for (int r : revs) {
                emitOne(r, prev, emitted);
                emitted.add(r);
                prev = r;
            }
        }

        /** Emits one revision using the base rules described on the {@code Group} class. */
        private void emitOne(int r, int prev, Set<Integer> emitted) throws IOException {
            int p1 = rl.p1(r);
            int p2 = rl.p2(r);
            int flags = version == 3 ? rl.flags(r) & 0xffff : 0;
            byte[] node = rl.node(r);
            byte[] link = linkNode.apply(r);
            int dp = rl.deltaParent(r);
            int wantV1 = prev >= 0 ? prev : p1;
            // A revision with a flag (censored, external storage), or a delta based on such a revision, cannot be resolved by the
            // receiver from stored text alone. Like Mercurial, send the full text without a base (version 01 fixes the base to the previous entry, so the base is written as empty)
            boolean flagged = (rl.flags(r) & 0xffff) != 0;
            boolean baseFlagged = version == 1 ? wantV1 >= 0 && (rl.flags(wantV1) & 0xffff) != 0
                    : (p1 >= 0 && (rl.flags(p1) & 0xffff) != 0) || (p2 >= 0 && (rl.flags(p2) & 0xffff) != 0);
            if (!flagged && (version == 1 ? !baseFlagged : true)) {
                boolean eligible = dp >= 0
                        && (version == 1 ? dp == wantV1 : (dp == p1 || dp == p2 || emitted.contains(dp)) && (rl.flags(dp) & 0xffff) == 0);
                if (eligible) {
                    byte[] delta = rl.storedDeltaCached(r, cache);
                    if (delta != null) {
                        w.addDelta(node, nodeOf(p1), nodeOf(p2), nodeOf(dp), link, flags, delta);
                        return;
                    }
                }
                if (version != 1 && dp < 0) {
                    // a revision stored as full text in the repository is sent as full text without a base, like Mercurial (observed with Mercurial 7.2 for the changelog)
                    sendFull(r, node, p1, p2, NULL, link, flags, 0);
                    return;
                }
                long len = textLength(r);
                int baseRev = version == 1 ? wantV1 : p1 >= 0 && (rl.flags(p1) & 0xffff) == 0 ? p1 : -1;
                if (baseRev >= 0 && len <= SMALL && textLength(baseRev) <= SMALL) {
                    byte[] delta = hgDelta(rl.rawTextCached(baseRev, cache), rl.rawTextCached(r, cache));
                    w.addDelta(node, nodeOf(p1), nodeOf(p2), nodeOf(baseRev), link, flags, delta);
                    return;
                }
                if (baseRev >= 0 && version == 1) {
                    // if large, stream the full text as one fragment replacing the whole base (the base text is not read)
                    sendFull(r, node, p1, p2, nodeOf(baseRev), link, flags, textLength(baseRev));
                    return;
                }
            }
            byte[] base = version == 1 ? nodeOf(wantV1) : NULL;
            sendFull(r, node, p1, p2, base, link, flags, 0);
        }

        /**
         * Builds the delta from the base to the new text, one fragment per differing region between matching line blocks (as in
         * the Bdiff format). It aims at the same bytes Mercurial computes when it cannot reuse a stored delta.
         */
        private static byte[] hgDelta(byte[] base, byte[] text) {
            if (java.util.Arrays.equals(base, text)) {
                return new byte[0];
            }
            int[] as = io.github.search5.hg4j.internal.diff.Bdiff.lineStarts(base);
            int[] bs = io.github.search5.hg4j.internal.diff.Bdiff.lineStarts(text);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            int ap = 0;
            int bp = 0;
            for (int[] b : io.github.search5.hg4j.internal.diff.Bdiff.blocks(base, as, text, bs)) {
                if (b[0] > ap || b[2] > bp) {
                    int from = as[ap];
                    int to = as[b[0]];
                    int tFrom = bs[bp];
                    int tTo = bs[b[2]];
                    writeInt(out, from);
                    writeInt(out, to);
                    writeInt(out, tTo - tFrom);
                    out.write(text, tFrom, tTo - tFrom);
                }
                ap = b[1];
                bp = b[3];
            }
            return out.toByteArray();
        }

        private static void writeInt(ByteArrayOutputStream o, int v) {
            o.write(v >>> 24);
            o.write(v >>> 16);
            o.write(v >>> 8);
            o.write(v);
        }

        /** Streams the full text as one fragment replacing {@code [0, baseLen)}. */
        private void sendFull(int r, byte[] node, int p1, int p2, byte[] base, byte[] link, int flags, long baseLen)
                throws IOException {
            long len = textLength(r);
            if (len == 0 && baseLen == 0) {
                // a delta that builds an empty text from an empty base has no fragment (same as Mercurial 7.2: an empty file revision has delta length 0)
                w.addDelta(node, nodeOf(p1), nodeOf(p2), base, link, flags, new byte[0]);
                return;
            }
            byte[] hunk = {0, 0, 0, 0, (byte) (baseLen >>> 24), (byte) (baseLen >>> 16), (byte) (baseLen >>> 8),
                    (byte) baseLen, (byte) (len >>> 24), (byte) (len >>> 16), (byte) (len >>> 8), (byte) len};
            w.addDelta(node, nodeOf(p1), nodeOf(p2), base, link, flags, 12 + len, o -> {
                o.write(hunk);
                rl.rawText(r, o);
            });
        }

        /** Returns the length of the revision text; when the index does not hold it, the text is read once and counted without keeping it. */
        private long textLength(int rev) throws IOException {
            int l = rl.fullLength(rev);
            if (l >= 0) {
                return l;
            }
            long[] n = {0};
            rl.rawText(rev, new OutputStream() {
                @Override
                public void write(int b) {
                    n[0]++;
                }

                @Override
                public void write(byte[] b, int off, int len) {
                    n[0] += len;
                }
            });
            return n[0];
        }
    }
}
