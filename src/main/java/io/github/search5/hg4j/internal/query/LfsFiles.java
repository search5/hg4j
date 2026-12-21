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
package io.github.search5.hg4j.internal.query;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import io.github.search5.hg4j.internal.lfs.LfsObjectDir;
import io.github.search5.hg4j.internal.revlog.Filelog;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Lists the LFS files and pointers of one revision.
 *
 * <p>Only pointers are read, so listing works even when the objects are missing. Nothing is written to the repository. An
 * unreadable pointer is reported as an error that names its path and changeset, never as an empty list.
 */
public final class LfsFiles {
    /**
     * One list entry.
     *
     * @param path repository path bytes
     * @param oid LFS object id; {@code null} for a deleted file
     * @param size object size from the pointer; -1 for a deleted file
     * @param deleted {@code true} for a file removed by the changeset (no pointer is available)
     * @param present only set when object checking was requested: whether the repository's own object directory holds the object
     *     with a length equal to the pointer's size; the user cache is not consulted. {@code null} otherwise
     */
    public record Item(byte[] path, @Nullable String oid, long size, boolean deleted, @Nullable Boolean present) {}

    private LfsFiles() {}

    /**
     * Lists the LFS files changed by the changeset.
     *
     * @param q query context
     * @param rev revision number
     * @param includeDeleted if {@code true}, LFS files removed by the changeset are added without a pointer
     * @param checkObjects if {@code true}, fill {@link Item#present()}
     * @return items sorted by unsigned path bytes; empty if the repository does not require {@code lfs}
     * @throws IOException if reading fails, or a pointer is corrupt ({@code CORRUPT})
     * @implNote The changed-files list of old history may repeat a path; each path is reported once. A deleted file is detected
     *     by a pointer in the first parent (the second parent if there is no first).
     */
    public static List<Item> changedBy(Query q, int rev, boolean includeDeleted, boolean checkObjects) throws IOException {
        RepoState st = q.state();
        if (!st.repo().requirements().contains("lfs")) {
            return List.of();
        }
        Query.Info info = q.info(rev);
        int parent = st.revlog().p1(rev) >= 0 ? st.revlog().p1(rev) : st.revlog().p2(rev);
        List<Item> out = new ArrayList<>();
        java.util.Set<java.nio.ByteBuffer> seen = new java.util.HashSet<>();
        for (byte[] path : info.files()) {
            if (!seen.add(java.nio.ByteBuffer.wrap(path))) {
                continue; // old history may list a path more than once in its files field
            }
            Query.PathEntryInfo e = entryOrNull(q, rev, path);
            if (e != null && !e.folder()) {
                Pointer p = pointerAt(st, path, e.nodeHex(), rev);
                if (p != null) {
                    out.add(item(st, path, p, checkObjects));
                }
            } else if (includeDeleted && parent >= 0) {
                Query.PathEntryInfo before = entryOrNull(q, parent, path);
                if (before != null && !before.folder() && pointerAt(st, path, before.nodeHex(), parent) != null) {
                    out.add(new Item(path, null, -1, true, null));
                }
            }
        }
        return sorted(out);
    }

    /**
     * Lists every LFS file in the manifest of the changeset.
     *
     * @param q query context
     * @param rev revision number
     * @param checkObjects if {@code true}, fill {@link Item#present()}
     * @return items sorted by unsigned path bytes; empty if the repository does not require {@code lfs}
     * @throws IOException if reading fails, or a pointer is corrupt ({@code CORRUPT})
     */
    public static List<Item> all(Query q, int rev, boolean checkObjects) throws IOException {
        RepoState st = q.state();
        q.info(rev);
        if (!st.repo().requirements().contains("lfs")) {
            return List.of();
        }
        List<Item> out = new ArrayList<>();
        for (Query.FileEntry f : q.manifest(rev)) {
            Pointer p = pointerAt(st, f.path(), f.nodeHex(), rev);
            if (p != null) {
                out.add(item(st, f.path(), p, checkObjects));
            }
        }
        return sorted(out);
    }

    private record Pointer(String oid, long size) {}

    private static Query.@Nullable PathEntryInfo entryOrNull(Query q, int rev, byte[] path) throws IOException {
        try {
            return q.entry(rev, path);
        } catch (QueryException e) {
            if (e.kind() == HgErrorKind.UNKNOWN) {
                return null;
            }
            throw e;
        }
    }

    private static @Nullable Pointer pointerAt(RepoState st, byte[] path, String nodeHex, int rev) throws IOException {
        Filelog fl = st.filelog(path);
        int frev = fl.revlog().find(HexFormat.of().parseHex(nodeHex));
        if (frev < 0) {
            throw new RepoFormatException(HgErrorKind.CORRUPT, "a file revision named by a manifest is missing");
        }
        if (!FileContents.isLfs(st, fl.revlog(), frev)) {
            return null;
        }
        try {
            FileContents.Pointer p = FileContents.pointer(fl.revlog(), frev, path);
            return new Pointer(p.oid(), p.size());
        } catch (RepoFormatException e) {
            String node = HexFormat.of().formatHex(st.revlog().node(rev)).substring(0, 12);
            throw new RepoFormatException(HgErrorKind.CORRUPT,
                    "lfs: corrupted pointer (" + io.github.search5.hg4j.internal.common.TextDecoding.decode(path, java.nio.charset.StandardCharsets.ISO_8859_1) + "@" + node + ")");
        }
    }

    private static Item item(RepoState st, byte[] path, Pointer p, boolean check) throws IOException {
        Boolean present = null;
        if (check) {
            present = LfsObjectDir.of(st.repo().layout()).length(p.oid()) == p.size();
        }
        return new Item(path, p.oid(), p.size(), false, present);
    }

    private static List<Item> sorted(List<Item> items) {
        items.sort(Comparator.comparing(Item::path, Arrays::compareUnsigned));
        return items;
    }
}
