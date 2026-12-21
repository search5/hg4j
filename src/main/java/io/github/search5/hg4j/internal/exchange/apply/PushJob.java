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

import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Request settings and results that push reception adds to the change application. When {@link ApplyJob#push} is set, the
 * applier processes parts in arrival order, handles {@code check:*}, {@code pushkey} and {@code bookmarks} parts inside the
 * same transaction, and decides phases by the push rules. Part handling itself is in {@code PushLogic}.
 *
 * @implNote Fields are mutable and written by the applier while it runs, so an instance belongs to one request and one thread.
 *     Replies are kept in request order so that the response lists them in the order the parts arrived.
 */
public final class PushJob {
    /** Whether the request arrived as bundle2 (hook variable {@code HG_BUNDLE2}). */
    public boolean bundle2 = true;
    /** {@code phases.publish}. */
    public boolean publishing = true;
    /** The {@code server.bookmarks-pushkey-compat} setting. */
    public boolean bookmarksPushkeyCompat = true;
    /** The {@code push.pushvars.server} setting (hook variables {@code HG_USERVAR_*}). */
    public boolean pushvarsServer;
    /** The application's LFS switch; used when checking objects of new LFS revisions. */
    public io.github.search5.hg4j.server.LfsServing lfsServing = io.github.search5.hg4j.server.LfsServing.FOLLOW_CONFIG;
    /** Destination of hook output and notice lines (one per request, in order). */
    public OutputStream out = OutputStream.nullOutputStream();
    /** Receives the id of the request part that subsequent output belongs to; a negative id means outside part processing. */
    public java.util.function.LongConsumer outputPart = id -> { };
    /** Ids of processed parts in arrival order (the slots of {@code reply:*} and {@code output} in the response). */
    public final java.util.Set<Long> partOrder = new java.util.LinkedHashSet<>();
    /** Return the output separately instead of putting it into the response's {@code output} part (SSH error channel). */
    public boolean outputToChannel;

    // ------------------------------------------------------------------ results

    /**
     * One part to put into the response, answering a request part.
     *
     * @param type the reply part kind
     * @param mandatory whether the reply part is mandatory
     * @param inReplyTo the id of the request part it answers
     * @param value the {@code return} value or the text, or {@code null} when there is none
     */
    public record Reply(String type, boolean mandatory, long inReplyTo, @Nullable String value) {}

    /** One entry per request part in arrival order ({@code reply:changegroup}, {@code reply:pushkey}). */
    public final List<Reply> replies = new ArrayList<>();
    /** Result number of a bundle1 request. */
    public int bundle1Result = 1;
    /** Nodes of existing changesets that this request moved out of secret, in application order. */
    public final List<byte[]> revealed = new ArrayList<>();
    /** Whether the bundle2 carried a {@code replycaps} part. */
    public boolean sawReplycaps;
    /** Whether a transaction was opened and then aborted (notice line {@code transaction abort!}). */
    public boolean aborted;
    /** The {@code error} capability values of the received {@code replycaps}. */
    public final List<String> peerErrorKinds = new ArrayList<>();
    // The count of post-hoc shell pushkey hooks owed for an aborted request is not tracked.

    /**
     * A pushkey entry that passed {@code prepushkey}, kept for the post hooks. {@code compat} marks an entry that came from the
     * {@code bookmarks} part (otherwise from a {@code pushkey} part); {@code ok} is that part's result ({@code HG_RET}).
     *
     * @param namespace the pushkey namespace
     * @param key the key
     * @param oldValue the old value
     * @param newValue the new value
     * @param compat whether the entry came from the {@code bookmarks} part
     * @param ok whether the part succeeded
     */
    public record PushkeyDone(String namespace, String key, String oldValue, String newValue, boolean compat, boolean ok) {}

    public final List<PushkeyDone> pushkeysDone = new ArrayList<>();
}
