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

import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import io.github.search5.hg4j.internal.exchange.Part;
import io.github.search5.hg4j.internal.query.ObsStore;
import io.github.search5.hg4j.internal.write.ObsMarkerRefusedException;
import io.github.search5.hg4j.internal.write.ObsStoreWriter;
import io.github.search5.hg4j.server.Decision;
import io.github.search5.hg4j.server.ObsMarkerPolicy;
import io.github.search5.hg4j.server.RequestContext;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.nio.file.Path;
import org.jspecify.annotations.Nullable;

/**
 * Receives the {@code obsmarkers} parts of one request: checks the form, applies the limits, appends the new
 * markers inside the open transaction and counts what changed.
 *
 * @implNote One writer serves the whole request, so a marker repeated in a later part is found as a duplicate. The limits are on
 *     the sum of payload bytes of all parts and on the records read (duplicates included); both are checked while reading, so a
 *     request cannot make the server read on after the limit. Markers are never held as a list.
 */
final class ObsIntake {
    private final ChangeApplier applier;
    private final ApplyJob job;
    private @Nullable ObsStoreWriter writer;
    private long bytesRead;
    private long recordsRead;
    private final BitSet counted = new BitSet();
    private long servedObsoleted;
    private long allObsoleted;
    private long newMarkers;

    ObsIntake(ChangeApplier applier, ApplyJob job) {
        this.applier = applier;
        this.job = job;
    }

    long newMarkers() {
        return newMarkers;
    }

    long obsoletedServed() {
        return servedObsoleted;
    }

    long obsoletedAll() {
        return allObsoleted;
    }

    /** Reads one part, appends its new markers, and reports the effect lines. */
    void part(Part p) throws IOException {
        applier.ensureTx();
        if (writer == null) {
            writer = ObsStoreWriter.open(applier.transaction());
        }
        ObsStoreWriter w = writer;
        Long maxBytes = job.repo.environment().limits().maxObsMarkerBytes();
        Long maxRecords = job.repo.environment().limits().maxObsMarkerRecords();
        long newBefore = w.added();
        long servedBefore = servedObsoleted;
        List<byte[]> precursors = new ArrayList<>();
        try (InputStream in = new Counting(p.payload(), maxBytes)) {
            ObsStore.readPart(in, m -> {
                if (maxRecords != null && ++recordsRead > maxRecords) {
                    throw new Refusal("obsolete marker limit of " + maxRecords + " records is exceeded", true);
                } else if (maxRecords == null) {
                    recordsRead++;
                }
                if (m.successors().stream().anyMatch(s -> isNull(s))) {
                    throw new Refusal("bad obsolescence marker detected: invalid successors nullid");
                }
                try {
                    if (w.add(m)) {
                        precursors.add(m.precursor());
                        if (precursors.size() >= 4096) {
                            countObsoleted(precursors, w);
                        }
                    }
                } catch (ObsMarkerRefusedException e) {
                    throw new Refusal(e.getMessage());
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });
        } catch (java.io.UncheckedIOException e) {
            throw e.getCause();
        } catch (Refusal e) {
            throw applier.obsRefusal(e.getMessage(), e.limit);
        } catch (RepoFormatException e) {
            throw applier.obsRefusal(e.getMessage());
        }
        countObsoleted(precursors, w);
        long added = w.added() - newBefore;
        newMarkers += added;
        applier.obsPartDone(p, added, servedObsoleted - servedBefore, newMarkers);
        job.obsEffects.newMarkers = newMarkers;
        job.obsEffects.obsoletedServed = servedObsoleted;
        job.obsEffects.obsoletedAll = allObsoleted;
    }

    /** Counts the changesets that became obsolete through these markers; a changeset is counted once per request. */
    private void countObsoleted(List<byte[]> precursors, ObsStoreWriter w) {
        for (byte[] pre : precursors) {
            int rev = applier.revOf(pre);
            if (rev < 0 || counted.get(rev)) {
                continue;
            }
            int phase = applier.phaseOf(rev);
            if (phase == 0 || w.hadPrecursor(pre)) {
                continue;
            }
            counted.set(rev);
            allObsoleted++;
            if (phase < 2) {
                servedObsoleted++;
            }
        }
        precursors.clear();
    }

    /** Before the transaction closes: shows the new markers to the application's policy. */
    void judge(@Nullable ObsMarkerPolicy policy, RequestContext context) throws IOException {
        ObsStoreWriter w = writer;
        if (w == null) {
            return;
        }
        w.flush();
        if (policy == null || w.added() == 0) {
            return;
        }
        long start = w.startOffset();
        Path file = applier.transaction().storeFile("obsstore");
        Iterable<io.github.search5.hg4j.server.ObsMarker> view = () -> new NewMarkers(file, start);
        Decision d = policy.check(view, w.added(), context);
        if (d != null && !d.allowed()) {
            throw applier.obsRefusal(d.reason() == null ? "obsolescence markers refused" : d.reason());
        }
    }

    private static boolean isNull(byte[] node) {
        for (byte b : node) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    private static final class Refusal extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private final boolean limit;

        Refusal(String m) {
            this(m, false);
        }

        Refusal(String m, boolean limit) {
            super(m, null, false, false);
            this.limit = limit;
        }
    }

    /** Counts the bytes read and refuses when the request's total passes the limit. */
    private final class Counting extends FilterInputStream {
        private final @Nullable Long max;

        Counting(InputStream in, @Nullable Long max) {
            super(in);
            this.max = max;
        }

        private void add(long n) {
            bytesRead += n;
            if (max != null && bytesRead > max) {
                throw new Refusal("obsolete marker data is larger than the limit of " + max + " bytes", true);
            }
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b >= 0) {
                add(1);
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0) {
                add(n);
            }
            return n;
        }
    }

    /** Streams the markers the writer appended, read back from the file; each is converted when it is asked for. */
    private static final class NewMarkers implements Iterator<io.github.search5.hg4j.server.ObsMarker> {
        private final java.util.concurrent.BlockingQueue<Object> queue = new java.util.concurrent.ArrayBlockingQueue<>(256);
        private Object next;
        private static final Object END = new Object();

        NewMarkers(Path file, long start) {
            Thread t = Thread.ofVirtual().unstarted(() -> {
                try {
                    ObsStore.scanFrom(file, start, m -> {
                        io.github.search5.hg4j.server.ObsMarker c = convert(m);
                        if (c != null) {
                            put(c);
                        }
                    });
                    put(END);
                } catch (IOException e) {
                    put(e);
                }
            });
            t.start();
        }

        private void put(Object o) {
            try {
                queue.put(o);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }

        @Override
        public boolean hasNext() {
            if (next == null) {
                try {
                    next = queue.take();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }
            if (next instanceof IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            return next != END;
        }

        @Override
        public io.github.search5.hg4j.server.ObsMarker next() {
            if (!hasNext()) {
                throw new NoSuchElementException();
            }
            io.github.search5.hg4j.server.ObsMarker m = (io.github.search5.hg4j.server.ObsMarker) next;
            next = null;
            return m;
        }

        private static io.github.search5.hg4j.server.@Nullable ObsMarker convert(io.github.search5.hg4j.internal.query.ObsMarker m) {
            if (m.precursor().length != 20 || m.successors().stream().anyMatch(s -> s.length != 20)) {
                return null;
            }
            List<NodeId> succ = new ArrayList<>();
            m.successors().forEach(s -> succ.add(NodeId.fromBytes(s)));
            List<NodeId> parents = null;
            if (m.parents() != null) {
                parents = new ArrayList<>();
                for (byte[] pb : m.parents()) {
                    parents.add(NodeId.fromBytes(pb));
                }
            }
            List<Map.Entry<String, String>> meta = new ArrayList<>();
            for (byte[][] kv : m.metadata()) {
                meta.add(Map.entry(new String(kv[0], StandardCharsets.ISO_8859_1), new String(kv[1], StandardCharsets.ISO_8859_1)));
            }
            return new io.github.search5.hg4j.server.ObsMarker(NodeId.fromBytes(m.precursor()), succ, m.flags(), m.time(),
                    m.tzSeconds(), parents, meta);
        }
    }

}
