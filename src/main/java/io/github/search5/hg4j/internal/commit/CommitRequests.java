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
package io.github.search5.hg4j.internal.commit;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.hooks.HgHooks;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;

/**
 * Input and result value types of the commit, sign and tag operations.
 *
 * <p>Fields that hold names, paths, users and messages are raw bytes and are used unchanged; no encoding is applied.
 * The request classes are mutable holders that are filled by the public layer and read once by {@link CommitEngine}.
 *
 * @implNote The request classes use public fields and are not thread safe; a request must not be modified while the
 *     engine runs it.
 */
public final class CommitRequests {
    private CommitRequests() {}

    /** How the parent of a new commit is chosen. */
    public sealed interface Parent {
        /** No parent was given: the target of the bookmark is used, and the request is rejected if there is none. */
        record None() implements Parent {}

        /** The null revision: the commit has no parent. */
        record Null() implements Parent {}

        /**
         * A changeset given by its hexadecimal node id.
         *
         * @param hex the node id in hexadecimal
         */
        record Node(String hex) implements Parent {}

        /**
         * A changeset given by its revision number.
         *
         * @param number the local revision number
         */
        record Rev(long number) implements Parent {}

        /**
         * The target of a bookmark.
         *
         * @param name the bookmark name in bytes
         */
        record Bookmark(byte[] name) implements Parent {}

        /**
         * The tip of a branch.
         *
         * @param name the branch name in bytes
         */
        record Branch(byte[] name) implements Parent {}
    }

    /** The bookmark target the caller expects to find, used to detect a concurrent move. */
    public sealed interface BookmarkExpectation {
        /** The target is not checked. */
        record Unchecked() implements BookmarkExpectation {}

        /** The bookmark must not exist. */
        record Absent() implements BookmarkExpectation {}

        /**
         * The bookmark must point at the given changeset.
         *
         * @param hex the expected node id in hexadecimal
         */
        record At(String hex) implements BookmarkExpectation {}
    }

    /**
     * One file change of a commit.
     *
     * <p>The {@code mode} character is {@code f} for a regular file, {@code x} for an executable, {@code l} for a symlink
     * and {@code -} to keep the mode of the parent.
     */
    public sealed interface Change {
        /**
         * Adds or replaces a file.
         *
         * @param path the file path in bytes
         * @param content the new content
         * @param mode the mode character
         * @param alt the ISO-8859-1 byte form of a path that was given as a string, or {@code null}; it is used when the
         *     parent manifest has no entry for the UTF-8 form but has one for this form
         */
        record Put(byte[] path, FileContent content, char mode, byte @Nullable [] alt) implements Change {
            /**
             * Creates a change without an alternative path form.
             *
             * @param path the file path in bytes
             * @param content the new content
             * @param mode the mode character
             */
            public Put(byte[] path, FileContent content, char mode) {
                this(path, content, mode, null);
            }
        }

        /**
         * Removes a file.
         *
         * @param path the file path in bytes
         * @param alt the ISO-8859-1 byte form of a path that was given as a string, or {@code null}; see {@link Put}
         */
        record Delete(byte[] path, byte @Nullable [] alt) implements Change {
            /**
             * Creates a removal without an alternative path form.
             *
             * @param path the file path in bytes
             */
            public Delete(byte[] path) {
                this(path, null);
            }
        }

        /**
         * Moves a file and records the copy source.
         *
         * @param from the old path in bytes
         * @param to the new path in bytes
         * @param content the content at the new path, or {@code null} to keep the content of the old path
         * @param mode the mode character
         * @param altFrom the ISO-8859-1 byte form of the old path, or {@code null}; see {@link Put}
         * @param altTo the ISO-8859-1 byte form of the new path, or {@code null}; see {@link Put}
         */
        record Rename(byte[] from, byte[] to, @Nullable FileContent content, char mode, byte @Nullable [] altFrom,
                byte @Nullable [] altTo) implements Change {
            /**
             * Creates a move without alternative path forms.
             *
             * @param from the old path in bytes
             * @param to the new path in bytes
             * @param content the content at the new path, or {@code null} to keep the old content
             * @param mode the mode character
             */
            public Rename(byte[] from, byte[] to, @Nullable FileContent content, char mode) {
                this(from, to, content, mode, null, null);
            }
        }

        /**
         * Copies a file and records the copy source; the source stays.
         *
         * @param from the source path in bytes
         * @param to the destination path in bytes
         * @param content the content at the destination, or {@code null} to take the content of the source
         * @param mode the mode character
         * @param altFrom the ISO-8859-1 byte form of the source path, or {@code null}; see {@link Put}
         * @param altTo the ISO-8859-1 byte form of the destination path, or {@code null}; see {@link Put}
         */
        record Copy(byte[] from, byte[] to, @Nullable FileContent content, char mode, byte @Nullable [] altFrom,
                byte @Nullable [] altTo) implements Change {
            /**
             * Creates a copy without alternative path forms.
             *
             * @param from the source path in bytes
             * @param to the destination path in bytes
             * @param content the content at the destination, or {@code null} to take the source content
             * @param mode the mode character
             */
            public Copy(byte[] from, byte[] to, @Nullable FileContent content, char mode) {
                this(from, to, content, mode, null, null);
            }
        }
    }

    /** Input shared by all request kinds. */
    public static class Common {
        /** How the parent is chosen. */
        public Parent parent = new Parent.None();
        /** Node id the resolved parent must have, or {@code null} for no check. */
        public @Nullable String expectedParentHex;
        /** Bookmark to move to the new changeset, or {@code null}. */
        public byte @Nullable [] bookmark;
        /** Expected target of {@link #bookmark}. */
        public BookmarkExpectation expectedBookmark = new BookmarkExpectation.Unchecked();
        /** Committer name in bytes. */
        public byte[] user = new byte[0];
        /** Commit time in seconds since the epoch. */
        public long time;
        /** Time zone offset in seconds, stored unchanged in the changelog entry; offsets outside -50400..43200 are rejected. */
        public int tz;
        /** Commit message in bytes, or {@code null} when none was given. */
        public byte @Nullable [] message;
        /** Phase of the new changeset: {@code public}, {@code draft}, {@code secret}, or {@code null} to follow the configuration. */
        public @Nullable String phase;
        /** Whether secret changesets are visible to the operation: as parent, as tag target, and when removing private tags. */
        public boolean includeSecret;
        /** Request-level hooks passed to the hook runner together with the configured hooks, or {@code null} for none. */
        public @Nullable HgHooks hooks;
        /** How long to wait for the store locks and the transaction locks, in milliseconds. */
        public long lockWaitMillis;
        /** Polled during long work; returns {@code true} to cancel. {@code null} means never cancelled. */
        public @Nullable BooleanSupplier cancelled;
    }

    /** A request to create one changeset. */
    public static final class Commit extends Common {
        /** Branch name for the new changeset, or {@code null} to inherit the parent branch. */
        public byte @Nullable [] branch;
        /** Whether the new changeset closes its branch. */
        public boolean close;
        /** Whether a commit without any file change is allowed. */
        public boolean allowEmpty;
        /** Whether a branch name that already exists but differs from the parent branch is accepted instead of rejected with {@code BRANCH}. */
        public boolean forceBranch;
        /** Extra metadata entries of the changeset. */
        public List<ExtraItem> extra = List.of();
        /** File changes, applied to the manifest of the parent. */
        public List<Change> changes = List.of();
        /** Content filters applied to file content before it is stored, or {@code null} to apply none. */
        public io.github.search5.hg4j.spi.@Nullable ContentFilters filters;
    }

    /**
     * Validates the target of a sign commit. It is called inside the lock, after the parent and the new phase are known.
     * A rejection is thrown as an exception and leaves the repository unchanged.
     */
    @FunctionalInterface
    public interface SignCheck {
        /**
         * Checks the sign target.
         *
         * @param state the repository state seen under the lock
         * @param includeSecret whether secret changesets are allowed
         * @param newPhase the phase the new changeset will get
         * @throws java.io.IOException to reject the request
         */
        void check(io.github.search5.hg4j.internal.query.RepoState state, boolean includeSecret, int newPhase) throws java.io.IOException;
    }

    /**
     * A request to commit one changeset that appends {@code lines} to the {@code .hgsigs} file of the parent.
     *
     * @apiNote The message is chosen by the caller and used as given, even if it only contains whitespace; the rejection
     *     of an empty message that applies to {@link Commit} does not apply here.
     */
    public static final class Sign extends Common {
        /** Lines to append to {@code .hgsigs}. */
        public List<byte[]> lines = List.of();
        /** Check of the sign target run under the lock, or {@code null} for none. */
        public @Nullable SignCheck check;
    }

    /**
     * One extra metadata entry of a changeset.
     *
     * @param key the key in bytes
     * @param value the value in bytes
     */
    public record ExtraItem(byte[] key, byte[] value) {
        /**
         * Tells whether a key and value of an extra entry a changeset made by this library may carry: the
         * key is not empty, is neither {@code branch} nor {@code close}, and has no {@code :}, NUL or newline; the value has no
         * NUL. Any of these would change meaning when the changeset text is read back.
         *
         * @return {@code true} if the entry is acceptable
         */
        public boolean acceptable() {
            String k = new String(key, java.nio.charset.StandardCharsets.UTF_8);
            if (k.isEmpty() || k.equals("branch") || k.equals("close") || k.indexOf(':') >= 0 || k.indexOf('\0') >= 0
                    || k.indexOf('\n') >= 0) {
                return false;
            }
            for (byte b : value) {
                if (b == 0) {
                    return false;
                }
            }
            return true;
        }
    }

    /** A request to add or remove tags. */
    public static final class Tag extends Common {
        /** Tag names in bytes, in input order. */
        public List<byte[]> names = List.of();
        /** Node id the tags point at, in hexadecimal, or {@code null} to use the parent. */
        public @Nullable String targetHex;
        /** Whether the tags are removed instead of added. */
        public boolean remove;
        /** Whether to skip the checks that reject an existing tag name and a parent that is not a head of its branch. */
        public boolean force;
    }

    /**
     * One bookmark move.
     *
     * @param name the bookmark name in bytes
     * @param oldHex the previous node id in hexadecimal, or {@code null} if the bookmark did not exist
     * @param newHex the new node id in hexadecimal, or {@code null} if the bookmark was deleted
     */
    public record BookmarkMove(byte[] name, @Nullable String oldHex, @Nullable String newHex) {}

    /**
     * One tag that was written.
     *
     * @param name the tag name in bytes
     * @param previousHex the node id the tag had before, or {@code null} if it was new
     * @param writtenHex the node id written to {@code .hgtags}
     */
    public record TagChange(byte[] name, @Nullable String previousHex, String writtenHex) {}

    /**
     * Result of an operation.
     *
     * @param nodeHex the node id of the resulting changeset in hexadecimal
     * @param alreadyExisted whether an identical changeset already existed and nothing new was stored
     * @param bookmarkMoves the bookmark moves made
     * @param tagChanges the tag changes made
     */
    public record Outcome(String nodeHex, boolean alreadyExisted, List<BookmarkMove> bookmarkMoves, List<TagChange> tagChanges) {}
}
