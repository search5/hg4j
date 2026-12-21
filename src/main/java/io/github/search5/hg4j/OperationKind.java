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
package io.github.search5.hg4j;

/**
 * Kind of an operation that changes the repository, used by hook contexts and event notifications.
 *
 * <p>Constants are only ever appended, so existing values stay compatible.
 *
 * @apiNote The same command always maps to the same value. For one write command, the
 *     {@code PRE_TRANSACTION} hook context ({@code TransactionContext.operation()}, and for commit-like
 *     commands {@code CommitContext.operation()}) and the {@code WRITE_COMPLETED} event
 *     ({@code HgEvent.operation}) carry the same value. Mapping: commit to {@code COMMIT}, tag to
 *     {@code TAG}, sign to {@code SIGN}, merge to {@code MERGE}, squash to {@code SQUASH}, graft to
 *     {@code GRAFT}, bookmark set, delete and rename to {@code BOOKMARK}, phase to {@code PHASE}, pull (from
 *     a local or a remote source) to {@code PULL}, unbundle (from a file or received by the server) to
 *     {@code UNBUNDLE}, rebuildFncache to {@code REBUILD_FNCACHE}, recover to {@code RECOVER}, rollback to
 *     {@code ROLLBACK}. {@code PUSHKEY}, {@code PUTLFILE} and {@code LFS_UPLOAD} are requests the server
 *     receives.
 * @apiNote fork has no value: it fills a new repository and leaves the source unchanged, so it produces
 *     neither an event nor a {@code PRE_TRANSACTION} hook.
 * @apiNote The event is emitted once, and only for a write that actually changed the repository. A phase
 *     change, rebuildFncache or recover that changed nothing, and a rollback preview, emit none.
 */
public enum OperationKind {
    /** Commit made without a working copy. */
    COMMIT,
    /** Tag commit. */
    TAG,
    /** Signature commit. */
    SIGN,
    /** Merge changeset. */
    MERGE,
    /** Squash. */
    SQUASH,
    /** Graft. */
    GRAFT,
    /** Unbundle from a file, and the wire unbundle the server receives. A pull made by this library is {@link #PULL}. */
    UNBUNDLE,
    /** Wire pushkey request (bookmark, phase) received by the server. The library's own bookmark and phase commands use {@link #BOOKMARK} and {@link #PHASE}. */
    PUSHKEY,
    /** The largefiles {@code putlfile} request. */
    PUTLFILE,
    /** LFS object upload. */
    LFS_UPLOAD,
    /** Rebuild of the fncache ({@code RebuildFncacheCommand}). */
    REBUILD_FNCACHE,
    /** Bookmark set, delete or rename. */
    BOOKMARK,
    /** Phase change. */
    PHASE,
    /** Pull made by this library, from a local or a remote source. */
    PULL,
    /** Recovery of an interrupted transaction. */
    RECOVER,
    /** Rollback of the last transaction. */
    ROLLBACK
}
