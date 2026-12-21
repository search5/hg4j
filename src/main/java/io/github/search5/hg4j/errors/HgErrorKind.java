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
package io.github.search5.hg4j.errors;

/**
 * Category of an error, the finer detail below the exception class.
 *
 * <p>The class is the unit an application handles differently; the kind is the detail. The names follow
 * Mercurial's rejection wording and are upper-case constants. The owning exception class is stated on each
 * group below. New kinds are only appended.
 *
 * @apiNote When one rule fits two kinds, the library follows a fixed priority order, so the kind raised for a
 *     given input is stable.
 */
public enum HgErrorKind {

    // ---- HgRepositoryException ----
    /** Not a repository: {@code .hg} is missing, or empty or half-created (neither {@code requires} nor {@code 00changelog.i} exists). */
    NOT_A_REPOSITORY,
    /** Unsupported requirement, a pending format included, or a share-safe marker that does not match the source. The message lists requirement names only, no path. */
    UNSUPPORTED_REQUIREMENT,
    /** Already exists: the target {@code .hg} of init (also a half-created one), or a non-empty target of fork. */
    ALREADY_EXISTS,
    /**
     * The repository lock was not obtained in time. Used only when the lock wait limit passed; if the command's
     * deadline passes while waiting, the kind is {@code TIMEOUT}. {@link HgRepositoryException#lockState()}
     * returns the owner seen at the timeout (null when none was readable); {@code HealthCommand} reads the current lock.
     */
    LOCKED,
    /** A previous write was abandoned, so writes are refused. Reads are not blocked. */
    ABANDONED,
    /**
     * A repository left half rolled back. Used in two cases: a marker exists and writes are refused, or the
     * rollback of an aborted transaction itself failed and a {@code journal} remains. In the second case the
     * write command carries the original failure as {@code getCause()} and the message points to
     * {@code recover}.
     */
    ROLLBACK_INCOMPLETE,
    /**
     * Corruption of data stored in the repository (the {@code requires} line format, the {@code sharedpath}
     * of a share, a revlog, a changeset, the dirstate and so on). A read guarantees it did not change the
     * repository. When it happens in the middle of a cursor, {@code HgCursorException} carries the same
     * kind. Errors in bytes received as a bundle or over the wire are not this kind but {@code BAD_BUNDLE},
     * {@code PROTOCOL} or {@code BAD_FORMAT}.
     */
    CORRUPT,
    /**
     * A configuration value error, an invalid {@code largefiles.patterns} or {@code .hgeol} pattern met by a commit,
     * or a syntax error or uninterpretable rule in {@code .hglfs} (raised by commit and merge commands). The message of a configuration syntax error is
     * {@code config error at <file name only>:<line>: <line text>}; the full path goes only to the log.
     */
    CONFIG,
    /** An input or output failure, including a target that is a file, missing permission, and an exception from the caller's {@code OutputStream}. The cause is attached. */
    IO,

    // ---- HgLookupException ----
    /**
     * A name, node, number or path was not found. In the default read scope a secret changeset gives this
     * kind. A path given to a read command that cannot open a filelog (a {@code ..} component, an absolute path, NUL; {@code .} components and repeated or
     * trailing {@code /} are removed first) is treated like a missing path and the message does not reveal the
     * path structure. In name resolution, a revset expression or an empty string is treated as a name and
     * gives this kind when not found.
     */
    UNKNOWN,
    /** The changeset is hidden (obsolete, archived or internal) and the handle's scope does not include hidden changesets. */
    HIDDEN,
    /** A prefix matches more than one changeset. */
    AMBIGUOUS,
    /** The path is not a file. */
    NOT_A_FILE,
    /** The path is not a folder. */
    NOT_A_FOLDER,
    /** An LFS object is missing (the exception carries path and oid). */
    LFS_MISSING,
    /** The revision was censored. */
    CENSORED,
    /** The tag to remove does not exist. */
    TAGMISSING,

    // ---- HgRejectedException (the request breaks a rule; repository unchanged) ----
    /** The expected parent or target differs from the actual one (concurrent edit). */
    CONCURRENT,
    /** A bookmark rule was violated. */
    BOOKMARK,
    /** A hook rejected the request. The message is {@code <hook name> hook failed}. */
    HOOK,
    /** Bad user text. */
    USER,
    /** Bad description text. */
    MESSAGE,
    /** Bad date. */
    DATE,
    /** Bad extra entry. */
    EXTRA,
    /** Bad branch name. */
    BRANCH,
    /** Rejection related to a closed head. */
    CLOSEHEAD,
    /** Nothing changed: a commit with no file change on the same branch, or a rollback with no rollback information. */
    NOCHANGE,
    /** Bad tag name. */
    TAGNAME,
    /** The tag already exists. */
    TAGEXISTS,
    /** The tag target is not a head. */
    TAGHEAD,
    /** The zero node was given as a target. */
    NULL,
    /** A secret rule was violated (a secret target, or a less hidden commit). */
    SECRET,
    /** A dangerous or invalid path. */
    PATH,
    /** A symlink rule was violated. */
    SYMLINK,
    /** A file named by the input does not exist. */
    MISSING,
    /** Content conflict. */
    CONFLICT,
    /** A merge was refused because of an ancestor relation: both parents are the same changeset, or the second is an ancestor of the first (also a graft base equal to its source). */
    ANCESTOR,
    /** There is nothing to do: the first merge parent is an ancestor of the second on the same branch. */
    NOTHING,
    /** An empty result or empty input. */
    EMPTY,
    /** Signature error. */
    SIGNATURE,
    /** An unsupported option or combination (including a pending format). */
    UNSUPPORTED_OPTION,
    /** Wrong use: a rejected format name or url-template, a bad pattern syntax, input that cannot be given to a stream bundle, a disabled rollback, and similar. */
    USAGE,
    /** A content filter threw an exception. */
    FILTER,
    /** The changeset is not a merge, but the second parent was asked for (diff with {@code setParentIndex(2)}). */
    NOMERGE,

    // ---- HgLimitException ----
    /** A file whose size is known only by reading it exceeded its limit. */
    TOO_LARGE,
    /** A commit input limit was exceeded. */
    TOO_BIG,
    /**
     * A resource limit (for example of diff). A list command (tags, branches, changesets, status and so on), a
     * merge or a receive that cannot fit in the heap also ends with this kind instead of
     * {@code OutOfMemoryError}. Applications tell it apart by the kind, not the message.
     */
    RESOURCE,
    /** An input limit (bytes or count) from {@link io.github.search5.hg4j.HgLimits} was exceeded. */
    LIMIT_EXCEEDED,
    /**
     * A concurrent request permit was not obtained in time. The server answers HTTP {@code 503} or SSH {@code abort: server busy}
     * instead of raising an exception; no exception of this kind is created today, although the exception mapping accepts it.
     */
    BUSY,

    // ---- HgTransportException family ----
    /** A transport error such as a failed connection or read. */
    TRANSPORT,
    /** The remote repository was not found. */
    REMOTE_NOT_FOUND,
    /** The repositories are unrelated (no common ancestor). */
    UNRELATED,
    /** Authentication is required or failed; {@code HgAuthException}. */
    AUTH,
    /** The address policy rejected the address; {@code HgAddressRejectedException}. */
    ADDRESS_REJECTED,

    // ---- HgFormatException ----
    /** A bundle format error. */
    BAD_BUNDLE,
    /** A wire protocol error. */
    PROTOCOL,
    /**
     * A format error in received bytes other than bundle and wire input. Corruption of data stored in the repository is {@code CORRUPT}.
     * No code raises this kind today; the exception mapping accepts it.
     */
    BAD_FORMAT,

    // ---- HgCancelledException ----
    /**
     * The application cancelled ({@code isCancelled()} or thread interrupt). Read queries report it as
     * {@code HgLookupException} (or {@code HgCursorException} while iterating a cursor) with this kind instead (annotate and archive throw
     * {@code HgCancelledException}).
     */
    CANCELLED,
    /**
     * The deadline passed. Write and exchange commands throw {@code HgCancelledException}; a read query throws
     * {@code HgLookupException} from {@code call()}, or {@code HgCursorException} whose {@code kind()} is this kind while a
     * cursor is read (annotate and archive are cancellable commands and throw {@code HgCancelledException}).
     */
    TIMEOUT,

    // ---- unchecked ----
    /** An unexpected internal error; {@code HgInternalException}. */
    INTERNAL
}
