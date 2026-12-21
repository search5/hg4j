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
package io.github.search5.hg4j.api;

import io.github.search5.hg4j.HgCursor;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.internal.query.Query;
import io.github.search5.hg4j.internal.query.RepoState;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.sig.LineStream;
import io.github.search5.hg4j.internal.sig.PublicKeys;
import io.github.search5.hg4j.internal.sig.SigReader;
import io.github.search5.hg4j.model.SigFileKind;
import io.github.search5.hg4j.model.SigLine;
import io.github.search5.hg4j.model.SignatureEntry;
import io.github.search5.hg4j.spi.HgEvent;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/** Implementations of the signature read commands {@code hg.signatures()} and {@code hg.sigLinesAt()}; they delegate to {@code internal.sig}. */
final class SigCommands {
    private SigCommands() {}

    private static final byte[] SIGS = ".hgsigs".getBytes(StandardCharsets.US_ASCII);

    /** Loads the public keys; a key that cannot be parsed is only reported as a warning event. */
    private static PublicKeys keys(HgImpl hg, @Nullable List<byte[]> list) {
        return PublicKeys.loadIndexed(list == null ? List.of() : list,
                (index, msg) -> hg.repo().notifyEvent(HgEvent.Kind.WARNING, null, msg,
                        Map.of("source", "signatures", "index", Integer.toString(index))));
    }

    static final class Signatures implements SignaturesCommand {
        private final HgImpl hg;
        private @Nullable List<byte[]> keys;
        private @Nullable Instant now;
        private @Nullable NodeId target;
        private Listing listing = Listing.VALID_ONLY;

        Signatures(HgImpl hg) {
            this.hg = hg;
        }

        @Override
        public SignaturesCommand setKeys(List<byte[]> publicKeys) {
            if (publicKeys == null) {
                throw new IllegalArgumentException("keys must not be null");
            }
            for (byte[] k : publicKeys) {
                if (k == null) {
                    throw new IllegalArgumentException("a key must not be null");
                }
            }
            List<byte[]> copy = new ArrayList<>(publicKeys.size());
            for (byte[] k : publicKeys) {
                copy.add(k.clone());
            }
            this.keys = copy;
            return this;
        }

        @Override
        public SignaturesCommand setNow(Instant now) {
            this.now = now;
            return this;
        }

        @Override
        public SignaturesCommand setTarget(NodeId target) {
            this.target = target;
            return this;
        }

        @Override
        public SignaturesCommand setListing(Listing listing) {
            this.listing = listing;
            return this;
        }

        @Override
        public HgCursor<SignatureEntry> call() throws HgLookupException, HgRepositoryException {
            Query q = hg.query();
            RepoState st = q.state();
            PublicKeys pk = keys(hg, keys);
            Instant at = now != null ? now : hg.environment().clock().instant();
            io.github.search5.hg4j.HgScope secret = q.scope();
            byte[] t = target == null ? null : target.toBytes();
            try {
                if (listing == Listing.VALID_ONLY) {
                    List<SignatureEntry> valid = SigReader.valid(st, secret, pk, at, t);
                    return ApiSupport.cursor(valid.iterator(), () -> { });
                }
                SigReader.EntryStream it = t == null ? SigReader.entries(st, secret, pk, at)
                        : SigReader.entries(st, secret, pk, at, t);
                return ApiSupport.cursor(it, it::close);
            } catch (IOException | RuntimeException e) {
                return fail(e);
            }
        }
    }

    /** Converts an internal exception into a lookup or repository error and throws it. */
    private static <T> T fail(Exception e) throws HgLookupException, HgRepositoryException {
        io.github.search5.hg4j.errors.HgException m = ApiSupport.map(e);
        if (m instanceof HgLookupException l) {
            throw l;
        }
        if (m instanceof HgRepositoryException r) {
            throw r;
        }
        throw new io.github.search5.hg4j.errors.HgInternalException("unexpected error while reading signatures", e);
    }

    static final class SigLinesAt implements SigLinesAtCommand {
        private final HgImpl hg;
        private @Nullable RevisionSelector revision;

        SigLinesAt(HgImpl hg) {
            this.hg = hg;
        }

        @Override
        public SigLinesAtCommand setRevision(RevisionSelector revision) {
            this.revision = revision;
            return this;
        }

        @Override
        public HgCursor<SigLine> call() throws HgLookupException, HgRepositoryException {
            Query q = hg.query();
            try {
                Query.Resolved r = ApiSupport.resolve(q, revision);
                int rev = r.rev();
                String filenode;
                try {
                    Query.PathEntryInfo e = q.entry(rev, SIGS);
                    if (e.folder()) {
                        return ApiSupport.cursor(List.<SigLine>of().iterator(), () -> { });
                    }
                    filenode = e.nodeHex();
                } catch (io.github.search5.hg4j.internal.query.QueryException e) {
                    if (e.kind() == HgErrorKind.UNKNOWN) {
                        return ApiSupport.cursor(List.<SigLine>of().iterator(), () -> { });
                    }
                    throw e;
                }
                Revlog fl = q.state().filelog(SIGS).revlog();
                int frev = fl.find(HexFormat.of().parseHex(filenode));
                if (frev >= 0 && (fl.flags(frev) & Revlog.FLAG_CENSORED) != 0) {
                    SigLine c = new SigLine(0, "", "", new byte[0], null, SigLine.State.CENSORED);
                    return ApiSupport.cursor(List.of(c).iterator(), () -> { });
                }
                LineStream ls = LineStream.of(out -> q.cat(rev, SIGS, out), SigFileKind.HGSIGS);
                Iterator<SigLine> it = ls;
                return ApiSupport.cursor(it, ls::close);
            } catch (IOException | RuntimeException e) {
                return fail(e);
            }
        }
    }
}
