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

import io.github.search5.hg4j.internal.format.ChangesetData;
import io.github.search5.hg4j.internal.lfs.LfsObjectDir;
import io.github.search5.hg4j.internal.lfs.Standin;
import io.github.search5.hg4j.internal.revlog.Filelog;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Set;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;

/**
 * Decides which LFS objects and largefiles must be answered as "not present" to an exchange request.
 *
 * <p>An object referenced only by secret (or higher phase) changesets is hidden, because an oid is a content hash and a
 * lookup would otherwise confirm the existence of known content and allow fetching it. An object referenced by at least one
 * visible changeset, or by no changeset at all (uploaded only), is served.
 *
 * @implNote One instance is created per request. If there are no secret changesets nothing is read. The visible history is
 *     scanned (once) only when a name that occurs on the secret side is asked about. Both scans are cached in the instance;
 *     the class is not thread-safe.
 */
public final class SecretObjects {
    private final OpenRepo repo;
    private final boolean large;
    private @Nullable RepoState state;
    private @Nullable Set<String> inSecret;
    private @Nullable Set<String> secretOnly;

    private SecretObjects(OpenRepo repo, boolean large) {
        this.repo = repo;
        this.large = large;
    }

    /** Creates the filter for LFS objects (oids). */
    public static SecretObjects lfs(OpenRepo repo) {
        return new SecretObjects(repo, false);
    }

    /** Creates the filter for largefiles (SHA-1 hashes). */
    public static SecretObjects largefiles(OpenRepo repo) {
        return new SecretObjects(repo, true);
    }

    /**
     * Tells whether the object must be hidden.
     *
     * @param id LFS oid or largefile SHA-1
     * @return {@code true} if only secret changesets reference it; {@code false} if the repository lacks the matching
     *     requirement ({@code lfs} or {@code largefiles})
     * @throws IOException if the history cannot be read
     */
    public boolean hidden(String id) throws IOException {
        if (!repo.requirements().contains(large ? "largefiles" : "lfs")) {
            return false;
        }
        Set<String> candidates = inSecret;
        if (candidates == null) {
            candidates = new HashSet<>();
            RepoState st = RepoState.of(repo);
            state = st;
            walk(st, true, candidates::add);
            inSecret = candidates;
        }
        if (!candidates.contains(id)) {
            return false;
        }
        Set<String> only = secretOnly;
        if (only == null) {
            only = new HashSet<>(candidates);
            walk(java.util.Objects.requireNonNull(state), false, only::remove);
            secretOnly = only;
        }
        return only.contains(id);
    }

    /** Hash a standin points to; a standin stored through LFS is read from the object content. {@code null} if unreadable. */
    private static @Nullable String standinHash(RepoState st, Filelog fl, int frev, byte[] path) throws IOException {
        if (!FileContents.isLfs(st, fl.revlog(), frev)) {
            return Standin.readHash(fl, frev);
        }
        try {
            FileContents.Pointer p = FileContents.pointer(fl.revlog(), frev, path);
            return Standin.readStoredHash(LfsObjectDir.of(st.repo().layout()), p.oid(), p.size());
        } catch (io.github.search5.hg4j.internal.error.RepoFormatException | java.nio.file.NoSuchFileException e) {
            return null;
        }
    }

    /** Passes on the names of all objects referenced by files changed in secret changesets ({@code secret}) or in all others. */
    private void walk(RepoState st, boolean secret, Consumer<String> out) throws IOException {
        byte[] phases = st.phases();
        Query q = null;
        for (int rev = 0; rev < phases.length; rev++) {
            if (phases[rev] >= 2 != secret) {
                continue;
            }
            if (q == null) {
                q = Query.of(st, io.github.search5.hg4j.HgScope.INCLUDING_SECRET);
            }
            ChangesetData d = st.changelog().read(rev);
            ManifestText m = q.mf(rev);
            for (byte[] path : d.files()) {
                boolean standin = new String(path, StandardCharsets.ISO_8859_1).startsWith(".hglf/");
                if (large && !standin) {
                    continue;
                }
                int line = m.find(path);
                if (line < 0) {
                    continue;
                }
                Filelog fl = st.filelog(path);
                int frev = fl.revlog().find(HexFormat.of().parseHex(m.nodeHex(line)));
                if (frev < 0) {
                    continue;
                }
                if (large) {
                    String hash = standinHash(st, fl, frev, path);
                    if (hash != null) {
                        out.accept(hash);
                    }
                } else if (FileContents.isLfs(st, fl.revlog(), frev)) {
                    try {
                        out.accept(FileContents.pointer(fl.revlog(), frev, path).oid());
                    } catch (io.github.search5.hg4j.internal.error.RepoFormatException e) {
                        // an unreadable pointer references no object
                    }
                }
            }
        }
    }
}
