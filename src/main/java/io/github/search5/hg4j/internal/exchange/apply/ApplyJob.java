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

import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.internal.exchange.ExchangeLimits;
import io.github.search5.hg4j.internal.query.ObjectFetch;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.txn.Transaction;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import org.jspecify.annotations.Nullable;

/**
 * Parameter object for one change application. The received data is already in a temporary file (bundle1 or bundle2); the
 * request is applied under the repository lock in one transaction. Push reception uses the same shape (a bundle received into
 * a temporary file) and sets {@link #push}.
 *
 * @implNote The fields are public and mutable because callers fill in only what they need; the defaults are those of a plain
 *     {@code unbundle} (phase mode {@link PhaseMode#FILE}, content verification on, lock wait 10 minutes, ingest lanes chosen
 *     from the core count). {@link #limits} starts from the environment limits.
 */
public final class ApplyJob {
    /** Set by the applier once the transaction is closed (the application is durable), so that a later failure is not reported as a rejection. */
    public boolean committed;

    /** How the phase of new changesets is decided. */
    public enum PhaseMode {
        /** Bundle file (unbundle): only new changesets get a phase (phase-heads, then targetphase, else draft); existing ones stay. */
        FILE,
        /** Pull from a remote: follows the remote's phases; existing changesets only move to a lower phase (as Mercurial 7.2 does). */
        PULL,
        /** All new changesets are secret; existing ones are unchanged. */
        SECRET,
        /** Push reception: a publishing server makes the contained changesets and their ancestors public, otherwise new ones are draft. */
        PUSH
    }

    /**
     * Installation step called right after the transaction is opened and before repository state is read (stream clone: places
     * the unpacked revlog files). Returns the nodes of the installed changesets in revision order. A failure rolls back the
     * whole application; the bundle content that follows (changegroup, phases, bookmarks) is applied on top of the installed
     * state in the same transaction.
     */
    @FunctionalInterface
    public interface Installer {
        /** Installs the files within {@code tx}; returns the installed changeset nodes in revision order. */
        List<byte[]> install(Transaction tx) throws IOException;
    }

    /** Phase information from the remote: whether it is publishing and the phase per node ({@code -1} when the remote lacks it). */
    public record RemotePhases(boolean publishing, Function<byte[], Integer> phaseOf) {}

    /** A bookmark to place in the same transaction. */
    public record Placement(String name, byte[] node, boolean force) {}

    /** The open repository to apply into. */
    public final OpenRepo repo;
    /** Temporary file holding the received data, or {@code null} when {@link #installer} supplies the content. */
    public final @Nullable Path bundleFile;
    /** Name of the transaction; a name starting with {@code pull} also marks the operation as a pull for hooks and cancellation. */
    public String txnName = "unbundle";
    /** Receives the text of the bundle's {@code output} parts line by line; discarded by default. */
    public java.util.function.Consumer<String> output = line -> { };
    /** Value of the hook variable {@code HG_SOURCE}. */
    public String hookSource = "unbundle";
    /** Value of the hook variable {@code HG_URL}, or {@code null} when none is set. */
    public @Nullable String hookUrl;
    /** Source URL text compared with the {@code [paths]} aliases (see {@link SourceAlias}); when absent no alias suffix is used (only the number). */
    public @Nullable String sourceKey;
    /** Extra description lines for the transaction (lines already contained in the transaction name are dropped). */
    public List<String> undoLines = List.of();
    /** Hooks to run around the application, or {@code null} for none. */
    public @Nullable HgHooks hooks;
    /** How long to wait for the repository lock, in milliseconds (default 10 minutes). */
    public long lockWaitMillis = 600_000;
    /** Polled during the application; returning {@code true} cancels it. */
    public BooleanSupplier cancelled = () -> false;
    /** Bundle read limits. Starts from the environment's {@code HgLimits}; push reception replaces it with a set that adds the optional limits. */
    public ExchangeLimits limits;
    /** Heap budget in bytes for received texts; older texts spill to a temporary file beyond it. Tests lower it. */
    public long textCacheBytes = 16L << 20;
    /**
     * Number of lanes (threads) that process received manifest and filelog revisions side by side: 0 means sequentially, a
     * negative value follows the number of cores. Push reception always runs sequentially. Tests set the value.
     */
    public int ingestLanes = -1;
    /** How the phase of new changesets is decided. */
    public PhaseMode phaseMode = PhaseMode.FILE;
    /**
     * Whether the content hash (node) of received revisions is recomputed and compared. Push reception always does this
     * regardless of the value. Turning it off only skips the recomputation; the structural checks stay.
     */
    public boolean verifyContent = true;
    /** Phase information from the remote, or {@code null} when there is none. */
    public @Nullable RemotePhases remote;
    /** In {@code PULL} mode, the set of already existing changesets whose phase may change; null means no restriction. */
    public java.util.function.@Nullable Predicate<byte[]> pullRange;
    /** Remote bookmarks of a pull (name as UTF-8 text, 20-byte node); only entries that already passed validation. */
    public Map<String, byte[]> remoteBookmarks = Map.of();
    /** Bookmark names given with pull {@code -B}. */
    public Set<String> importBookmarks = Set.of();
    /** Tells whether a bookmark name is excluded from the exchange. */
    public Predicate<String> bookmarkExcluded = n -> false;
    /** Suffix for diverged names; null means a number is used. */
    public @Nullable String divergeSuffix;
    /** Bookmarks to place in the same transaction. */
    public List<Placement> placements = List.of();
    /** Remote bookmarks already skipped before the application (for example invalid names); added to the result. */
    public List<ApplyResult.SkippedBookmark> preSkipped = List.of();
    /**
     * Function that fetches the objects referenced by new revisions (object fetching of a pull). It is called before the
     * transaction is closed; objects that could not be fetched are reported in the result. When absent nothing is fetched.
     */
    public @Nullable Function<List<ObjectFetch.Want>, ObjectFetch.Result> objectFetcher;
    /** Whether remote bookmarks are applied (not for a secret pull). */
    public boolean applyRemoteBookmarks;

    /** When set, called right after the transaction is opened to place files (stream clone). */
    public @Nullable Installer installer;
    /** True when the source is a bundle2 file that is not read through {@link #bundleFile} but placed by {@link #installer} (unbundle of a stream bundle); feeds the hook variable {@code HG_BUNDLE2}. */
    public boolean installsBundle2;

    /** Whether {@code obsmarkers} parts are received; when off, a mandatory one is refused and an advisory one is dropped. */
    public boolean evolutionExchange;
    /** The application's decision on the new markers of a request; {@code null} allows everything. Used by server reception only. */
    public io.github.search5.hg4j.server.@Nullable ObsMarkerPolicy obsMarkerPolicy;
    /** Whether {@code check:updated-heads} follows the topic groups. */
    public boolean topicSupport;
    /** Whether a publishing request that raises the number of heads without a topic is refused. */
    public boolean rejectPublishCreatingHeads;
    /** The application's decision on a request that publishes changesets; {@code null} allows everything. */
    public io.github.search5.hg4j.server.@Nullable PublishPolicy publishPolicy;
    /** The authenticated user of the request, for {@link #obsMarkerPolicy}; {@code null} when anonymous or not a server request. */
    public @Nullable String remoteUser;
    /** What the received {@code obsmarkers} parts changed; written by the applier. */
    public final ObsEffects obsEffects = new ObsEffects();

    /** Effect of the {@code obsmarkers} parts of one application. */
    public static final class ObsEffects {
        /** Markers that were new. */
        public long newMarkers;
        /** Changesets that became obsolete, in the range the server shows (the number reported to clients). */
        public long obsoletedServed;
        /** Changesets that became obsolete, also those outside the range the server shows. */
        public long obsoletedAll;
    }

    /** Push reception request and result; when set, parts are processed with the push rules. */
    public @Nullable PushJob push;

    /**
     * Creates a job.
     *
     * @param repo the open repository to apply into
     * @param bundleFile temporary file holding the received data, or null when {@link #installer} supplies the content
     */
    public ApplyJob(OpenRepo repo, @Nullable Path bundleFile) {
        this.repo = repo;
        this.bundleFile = bundleFile;
        this.limits = ExchangeLimits.of(repo.environment().limits());
    }
}
