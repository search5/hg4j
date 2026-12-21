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
package io.github.search5.hg4j.internal.merge;

import io.github.search5.hg4j.errors.HgErrorKind;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Value types of a tree merge: file entries, per-path results, conflicts, warnings, the refusal exception and the result plan.
 *
 * @apiNote Paths are bytes carried as ISO-8859-1 strings, so string order equals byte order.
 */
public final class MergeModel {
    private MergeModel() {}

    /** Conflict kinds, declared in priority order. */
    public enum Kind {
        /** Conflict about the path itself, such as differing renames or a file-versus-directory clash. */
        PATH,
        /** A largefile standin ({@code .hglf/} path) differs on both sides. */
        LARGE,
        /** One side deleted the file and the other modified it. */
        DELETE,
        /** A symlink conflicts with other content. */
        SYMLINK,
        /** Binary content differs on both sides. */
        BINARY,
        /** Text content conflicts in the line merge. */
        CONTENT
    }

    /**
     * One file revision with its flag.
     *
     * @param path file path (ISO-8859-1 bytes as text)
     * @param node 40-digit hex filelog node
     * @param flag manifest flag: empty string, {@code x} (executable) or {@code l} (symlink)
     */
    public record Ent(String path, String node, String flag) {
        boolean same(@Nullable Ent o) {
            return o != null && node.equals(o.node) && flag.equals(o.flag);
        }

        boolean symlink() {
            return flag.equals("l");
        }
    }

    /** How the content of a new revision is determined. */
    public enum Content {
        /** The content of one side ({@code ours}) is the result because both sides have the same content. */
        SAME,
        /** A line-by-line merge. */
        LINES,
        /** The content of one entry is taken over to a new path (a file revision of another path becomes a new revision here). */
        TAKE
    }

    /** The result for one path. */
    public static final class Res {
        /** Result type. */
        public enum Type {
            /** The path is absent from the result. */
            ABSENT,
            /** An existing file revision is used unchanged. */
            ENTRY,
            /** A new file revision has to be written. */
            NEWREV,
            /** The path is in conflict. */
            CONFLICT
        }

        /** Result type. */
        public final Type type;
        /** For {@code ENTRY}: the file revision that is used as is (the entry's path names the filelog). */
        public final @Nullable Ent entry;
        /** Manifest flag of the result. */
        public final String flag;
        /** Conflict kind for {@code CONFLICT}, otherwise {@code null}. */
        public final @Nullable Kind kind;
        /** For a conflict: the result that stays in the working result, or {@code null}. */
        public final @Nullable Res kept;
        /** How the content of a new revision is determined. */
        public final Content content;
        /** Merge base entry, or {@code null}. */
        public final @Nullable Ent base;
        /** Entry of the local side, or {@code null}. */
        public final @Nullable Ent ours;
        /** Entry of the other side, or {@code null}. */
        public final @Nullable Ent theirs;
        /** Copy record for a file merged across a rename: the source path. */
        public final @Nullable String copyPath;
        /** Copy record for a file merged across a rename: the source node. */
        public final @Nullable String copyNode;
        /** For {@code CONFLICT}/{@code CONTENT}: whether the line merge left conflict markers in the text. */
        public final boolean markedText;

        private Res(Type type, @Nullable Ent entry, String flag, @Nullable Kind kind, @Nullable Res kept, Content content, @Nullable Ent base,
                @Nullable Ent ours, @Nullable Ent theirs, @Nullable String copyPath, @Nullable String copyNode, boolean markedText) {
            this.type = type;
            this.entry = entry;
            this.flag = flag;
            this.kind = kind;
            this.kept = kept;
            this.content = content;
            this.base = base;
            this.ours = ours;
            this.theirs = theirs;
            this.copyPath = copyPath;
            this.copyNode = copyNode;
            this.markedText = markedText;
        }

        static final Res ABSENT = new Res(Type.ABSENT, null, "", null, null, Content.SAME, null, null, null, null, null, false);

        static Res entry(Ent e, String flag) {
            return new Res(Type.ENTRY, e, flag, null, null, Content.SAME, null, null, null, null, null, false);
        }

        static Res newRev(Content c, @Nullable Ent base, @Nullable Ent ours, @Nullable Ent theirs, String flag, @Nullable String copyPath,
                @Nullable String copyNode) {
            return new Res(Type.NEWREV, null, flag, null, null, c, base, ours, theirs, copyPath, copyNode, false);
        }

        /** Takes the content of an existing entry as a new revision of this path (files taken over by squash and graft). */
        static Res takeOf(Ent e, String flag) {
            return new Res(Type.NEWREV, null, flag, null, null, Content.TAKE, null, null, e, null, null, false);
        }

        static Res conflict(Kind k, @Nullable Res kept, @Nullable Ent base, @Nullable Ent ours, @Nullable Ent theirs, boolean marked,
                String flag) {
            return new Res(Type.CONFLICT, null, flag, k, kept, Content.LINES, base, ours, theirs, null, null, marked);
        }

        /**
         * Whether the path exists in the result.
         *
         * @return {@code false} for {@code ABSENT} and for a delete conflict that keeps nothing
         */
        public boolean present() {
            return type != Type.ABSENT && !(type == Type.CONFLICT && kept == null && kind == Kind.DELETE);
        }
    }

    /** The outcome class of one path against one merge base. */
    enum Shape {
        /** Both sides are equal (including both absent). */
        SAME,
        /** The local version stays. */
        OURS_STANDS,
        /** The local deletion stays. */
        STAYS_DELETED,
        /** The other side's version is adopted. */
        ADOPT_THEIRS,
        /** The file is removed. */
        FILE_REMOVED,
        /** One side deleted and the other modified the file: a conflict. */
        DELETE_AGAINST_EDIT,
        /** The contents of both sides are merged. */
        CONTENTS_MERGED,
        /**
         * The old name of a file whose changes were followed to a new name. A delete-versus-edit outcome from another base
         * wins over this (observed Mercurial behavior); otherwise it combines like {@link #FILE_REMOVED}.
         */
        FOLLOWED,
        /** Like {@link #FOLLOWED}, but the side that owns the name still has the base content: it stays deleted even if another base says "adopt theirs". */
        FOLLOWED_UNCHANGED,
        /** A file that was not in the base moved with a directory move to its new place; it wins over another base's "ours stands". */
        FOLLOWED_NEW,
        /** A {@link #FOLLOWED_UNCHANGED} case where the local side moved the file and the other side kept the old name unchanged: it stays deleted even against another base's delete-versus-edit. */
        MOVED_AWAY_THEIRS_UNCHANGED
    }

    /** A decision for one path: its shape against one base and the result. */
    record Dec(Shape shape, Res res) {}

    /**
     * One conflict.
     *
     * @param path conflicting path
     * @param kind conflict kind
     */
    public record Conflict(String path, Kind kind) {}

    /** Warning kinds. */
    public enum WarningKind {
        /** The file was renamed to different names on the two sides. */
        RENAMED_DIFFERENTLY,
        /** One side deleted the file and the other renamed it. */
        DELETE_VS_RENAME,
        /** The executable bit differs between the sides. */
        EXECUTABLE_BIT_DIFFERS
    }

    /**
     * One warning that is not a conflict.
     *
     * @param path affected path
     * @param kind warning kind
     */
    public record Warning(String path, WarningKind kind) {}

    /**
     * Refusal of a merge because of repository state or input errors, carrying an {@link HgErrorKind}.
     *
     * @apiNote Serialization of the extra fields is not supported; they are transient.
     */
    public static final class Refused extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final transient HgErrorKind kind;
        private final transient List<String> paths = new ArrayList<>();
        private final transient List<Missing> missing = new ArrayList<>();
        /** For a graft blocked by {@code LFS_MISSING}: the hex node of the source that was blocked. */
        public transient @Nullable String blockedSourceHex;
        /** For a graft blocked by {@code LFS_MISSING}: the hex nodes of the sources that were not processed. */
        public final transient List<String> unprocessedHex = new ArrayList<>();

        /**
         * An LFS object that is needed but missing.
         *
         * @param path path (internal text form)
         * @param oid object id, or {@code null} when the pointer has none
         * @param size size recorded in the pointer, or {@code -1} when unknown
         * @param changesetHex hex node of the changeset that needs it, or {@code null}
         */
        public record Missing(String path, @Nullable String oid, long size, @Nullable String changesetHex) {
            /**
             * Creates an entry without a changeset.
             *
             * @param path path (internal text form)
             * @param oid object id, or {@code null}
             * @param size size recorded in the pointer, or {@code -1}
             */
            public Missing(String path, @Nullable String oid, long size) {
                this(path, oid, size, null);
            }
        }

        /**
         * Returns the missing LFS objects (mutable; empty for other kinds of refusal).
         *
         * @return the live list of missing objects
         */
        public List<Missing> missing() {
            return missing;
        }

        /**
         * Creates a {@code LFS_MISSING} refusal that lists every missing object.
         *
         * @param all missing objects; their paths are also added to {@link #paths()}
         * @return the refusal
         */
        public static Refused lfsMissing(java.util.Collection<Missing> all) {
            Refused r = new Refused(HgErrorKind.LFS_MISSING, "lfs objects needed by the merge are missing (" + all.size() + ")");
            r.missing.addAll(all);
            for (Missing m : all) {
                r.paths.add(m.path());
            }
            return r;
        }

        /**
         * Creates a refusal.
         *
         * @param kind error kind
         * @param message message
         */
        public Refused(HgErrorKind kind, String message) {
            super(message);
            this.kind = kind;
        }

        /**
         * Returns the error kind.
         *
         * @return the kind
         */
        public HgErrorKind kind() {
            return kind;
        }

        /**
         * Returns the paths involved (mutable).
         *
         * @return the live list of paths
         */
        public List<String> paths() {
            return paths;
        }
    }

    /** Result plan: the full manifest of the local side and the paths that differ from it in the result. */
    public static final class Plan {
        /** Full manifest of the local side. */
        public final java.util.SortedMap<String, Ent> ours;
        /** Results for the paths that change relative to {@link #ours}. */
        public final java.util.SortedMap<String, Res> changes;
        /** Conflicts found. */
        public final List<Conflict> conflicts = new ArrayList<>();
        /** Warnings found, in insertion order. */
        public final java.util.Set<Warning> warnings = new java.util.LinkedHashSet<>();

        Plan(java.util.SortedMap<String, Ent> ours, java.util.SortedMap<String, Res> changes) {
            this.ours = ours;
            this.changes = changes;
        }

        /** When the destination is an ancestor of the source, a file absent from the destination but changed by the source is added instead of reported as a delete conflict. */
        void addInsteadOfDeleteConflicts() {
            java.util.Iterator<Conflict> it = conflicts.iterator();
            while (it.hasNext()) {
                Conflict c = it.next();
                Res r = changes.get(c.path());
                if (c.kind() == Kind.DELETE && ours.get(c.path()) == null && r != null && r.kept != null) {
                    changes.put(c.path(), r.kept);
                    it.remove();
                }
            }
        }
    }
}
