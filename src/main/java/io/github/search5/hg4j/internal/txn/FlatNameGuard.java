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
package io.github.search5.hg4j.internal.txn;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.format.ChangesetCodec;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.store.RepoLayout;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

/**
 * Rejects file names that would collide on a case-folding or normalizing file system in a repository without a {@code store}.
 *
 * <p>In that layout the file name of a filelog is the repository path itself. If the file system maps two paths that differ
 * only in case or Unicode form to one file, their filelogs would be mixed, so the transaction refuses to point at such a file
 * before it writes. Names that differ only in a directory spelling while the files differ are accepted. On a file system that
 * distinguishes the names, the guard does nothing.
 *
 * @apiNote A clash is reported as {@link HgErrorKind#UNSUPPORTED_OPTION}.
 * @implNote Instances are per transaction and synchronized. The file system probe, the directory listings and the set of
 *     file names recorded in the changelog are computed lazily and cached. The changelog scan is a full read, so it happens
 *     only when an existing file with a differing spelling makes it necessary.
 */
final class FlatNameGuard {
    private final RepoLayout layout;
    private @Nullable Boolean folding;
    /** Names seen in this transaction: folded key to the first spelling. */
    private final Map<String, String> seen = new HashMap<>();
    /** Names in the history (file lists of the changelog): folded key to spellings. Built on first use. */
    private @Nullable Map<String, Set<String>> history;
    private final Map<Path, Set<String>> listings = new HashMap<>();

    FlatNameGuard(RepoLayout layout) {
        this.layout = layout;
    }

    /**
     * Checks that the file {@code file} for the store name {@code logical} can be written without clashing with another
     * spelling.
     *
     * @param logical the store name ({@code data/<path>.i} or {@code .d}) as ISO-8859-1 decoded bytes; other names are ignored
     * @param file the resolved file on disk
     * @throws TxnException of kind {@code UNSUPPORTED_OPTION} on a clash
     * @throws IOException if the probe, a directory listing or the changelog cannot be read
     */
    synchronized void check(String logical, Path file) throws IOException {
        if (!logical.startsWith("data/") || logical.length() < 8 || !folds()) {
            return;
        }
        String name = new String(logical.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);
        String path = name.substring(5, name.length() - 2);
        String key = fold(path) + name.substring(name.length() - 2);
        String first = seen.get(key);
        if (first != null) {
            if (!first.equals(name)) {
                throw clash();
            }
            return;
        }
        if (Files.exists(file) && (!listed(file) || otherSpelling(path) || sharedThroughFolder(path, name, file))) {
            throw clash();
        }
        seen.put(key, name);
    }

    private static TxnException clash() {
        return new TxnException(HgErrorKind.UNSUPPORTED_OPTION,
                "a repository without a store cannot hold file names that differ only in case or form on this file system");
    }

    /** Tells whether the last name of {@code file} (a file or directory) appears with exactly this spelling in its parent listing. */
    private boolean listed(Path file) throws IOException {
        Path dir = file.getParent();
        String leaf = String.valueOf(file.getFileName());
        Set<String> names = listings.get(dir);
        if (names == null || !names.contains(leaf)) {
            names = new HashSet<>();
            try (Stream<Path> s = Files.list(dir)) {
                for (Path p : (Iterable<Path>) s::iterator) {
                    names.add(String.valueOf(p.getFileName()));
                }
            }
            listings.put(dir, names);
        }
        return names.contains(leaf);
    }

    /**
     * Asks the file system whether another path from the history or from this transaction is the same file as {@code file}.
     * Only done when a directory spelling differs from the listing; with all spellings exact nothing is read.
     *
     * @implNote The file system may fold more than {@link #fold} does (for example U+00DF and U+1E9E), so the decision is
     *     made with {@code isSameFile} and not by comparing text.
     */
    private boolean sharedThroughFolder(String path, String name, Path file) throws IOException {
        if (foldersListed(path, file)) {
            return false;
        }
        String suffix = name.substring(name.length() - 2);
        Set<String> others = new HashSet<>();
        history().values().forEach(others::addAll);
        for (String n : seen.values()) {
            others.add(n.substring(5, n.length() - 2));
        }
        others.remove(path);
        Path data = layout.storeDir().resolve("data");
        for (String other : others) {
            try {
                Path candidate = data.resolve(other + suffix);
                if (Files.exists(candidate) && Files.isSameFile(candidate, file)) {
                    return true;
                }
            } catch (java.nio.file.InvalidPathException e) {
                // a path that is not a valid name on this file system cannot be an existing file
            }
        }
        return false;
    }

    /** Tells whether every directory component of {@code path} appears with exactly that spelling in its parent listing. */
    private boolean foldersListed(String path, Path file) throws IOException {
        Path p = file;
        for (long i = path.chars().filter(c -> c == '/').count(); i > 0; i--) {
            p = p.getParent();
            if (!listed(p)) {
                return false;
            }
        }
        return true;
    }

    /** Tells whether the history holds a differently spelled path that folds to the same key. */
    private boolean otherSpelling(String path) throws IOException {
        Set<String> spellings = history().getOrDefault(fold(path), Set.of());
        return spellings.stream().anyMatch(n -> !n.equals(path));
    }

    /** Returns the file names of all changelog entries by folded key, reading the changelog on first use. */
    private Map<String, Set<String>> history() throws IOException {
        Map<String, Set<String>> h = history;
        if (h == null) {
            h = new HashMap<>();
            Revlog cl = Revlog.open(layout.storeDir().resolve("00changelog.i"), layout.storeDir().resolve("00changelog.d"));
            for (int r = 0; r < cl.count(); r++) {
                for (byte[] f : ChangesetCodec.parse(cl.rawText(r)).files()) {
                    String n = new String(f, StandardCharsets.UTF_8);
                    h.computeIfAbsent(fold(n), k -> new HashSet<>(1)).add(n);
                }
            }
            history = h;
        }
        return h;
    }

    /**
     * Probes whether the file system folds case or Unicode form, once, with a temporary file in the store directory whose name
     * contains a non-ASCII letter. When the probe cannot run, folding is assumed, which is the rejecting side.
     */
    private boolean folds() {
        Boolean known = folding;
        if (known == null) {
            known = Boolean.TRUE;
            try {
                Path probe = Files.createTempFile(layout.storeDir(), "hg4j-probe-é-", ".tmp");
                try {
                    String n = String.valueOf(probe.getFileName());
                    known = Files.exists(probe.resolveSibling(n.toUpperCase(Locale.ROOT)))
                            || Files.exists(probe.resolveSibling(Normalizer.normalize(n, Normalizer.Form.NFD)));
                } finally {
                    Files.deleteIfExists(probe);
                }
            } catch (IOException | java.nio.file.InvalidPathException e) {
                // when unsure, stay on the rejecting side
            }
            folding = known;
        }
        return known;
    }

    /** Folds a name for comparison: Unicode decomposition, removal of default-ignorable code points, and case folding. */
    static String fold(String name) {
        StringBuilder b = new StringBuilder(name.length());
        Normalizer.normalize(name, Normalizer.Form.NFD).codePoints().filter(c -> !ignorable(c)).forEach(b::appendCodePoint);
        return Normalizer.normalize(b.toString().toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT), Normalizer.Form.NFD);
    }

    /** Tells whether {@code c} has the Unicode property Default_Ignorable_Code_Point. */
    private static boolean ignorable(int c) {
        return c == 0xad || c == 0x34f || c == 0x61c || c >= 0x115f && c <= 0x1160 || c >= 0x17b4 && c <= 0x17b5
                || c >= 0x180b && c <= 0x180f || c >= 0x200b && c <= 0x200f || c >= 0x202a && c <= 0x202e
                || c >= 0x2060 && c <= 0x206f || c == 0x3164 || c >= 0xfe00 && c <= 0xfe0f || c == 0xfeff || c == 0xffa0
                || c >= 0xfff0 && c <= 0xfff8 || c >= 0x1bca0 && c <= 0x1bca3 || c >= 0x1d173 && c <= 0x1d17a
                || c >= 0xe0000 && c <= 0xe0fff;
    }
}
