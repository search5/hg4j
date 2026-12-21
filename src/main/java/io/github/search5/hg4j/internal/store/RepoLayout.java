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
package io.github.search5.hg4j.internal.store;

import io.github.search5.hg4j.internal.error.RepoFormatException;
import io.github.search5.hg4j.errors.HgErrorKind;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;

/**
 * Layout of an opened repository: the merged requirement names, the store directory, and share information.
 *
 * <p>Opening only reads files and never changes the repository format. Everything except the requirement set is
 * immutable.
 *
 * @apiNote Thread safe: the requirement set is a {@code volatile} immutable snapshot that is replaced as a whole, and the
 *     methods that replace it are synchronized. A reader that calls {@link #requirements()} twice may see two different
 *     snapshots.
 * @implNote The store layout ({@link StoreLayout}) is computed once at open time from {@code store}, {@code fncache} and
 *     {@code dotencode}; later changes to the requirement set never recompute it.
 */
public final class RepoLayout {
    /** The requirement names this library supports; any other name makes {@link #open} fail. */
    static final Set<String> SUPPORTED = Set.of("revlogv1", "store", "fncache", "dotencode", "generaldelta",
            "sparserevlog", "revlog-compression-zstd", "share-safe", "delta-info-revlog", "exp-compression-zstd",
            "bookmarksinstore", "lfs", "internal-phase-2", "persistent-nodemap", "dirstate-v2",
            "dirstate-tracked-key-v1", "shared", "relshared", "largefiles");

    private final Path root;
    private final Path hgDir;
    private final Path storeDir;
    private volatile SortedSet<String> requirements;
    private final StoreLayout storeLayout;
    private final boolean shared;
    private final Path storeOwnerHg;

    private RepoLayout(Path root, Path hgDir, Path storeDir, Path storeOwnerHg, SortedSet<String> requirements,
            boolean shared) {
        this.storeOwnerHg = storeOwnerHg;
        this.root = root;
        this.hgDir = hgDir;
        this.storeDir = storeDir;
        this.requirements = Collections.unmodifiableSortedSet(requirements);
        this.storeLayout = StoreLayout.of(requirements);
        this.shared = shared;
    }

    /**
     * Opens the repository whose {@code .hg} directory is directly under {@code root}.
     *
     * @param root the repository root (the directory that contains {@code .hg})
     * @return the layout of the repository
     * @throws IOException on I/O failure
     * @throws RepoFormatException with {@link HgErrorKind#NOT_A_REPOSITORY} when {@code .hg} is missing or has neither
     *     {@code requires} nor {@code 00changelog.i}; with {@link HgErrorKind#CORRUPT} for a malformed or missing
     *     {@code requires}, {@code store/requires} or {@code sharedpath}; with {@link HgErrorKind#UNSUPPORTED_REQUIREMENT}
     *     when a requirement is not supported or the share and its source disagree about {@code share-safe}; with
     *     {@link HgErrorKind#IO} when a metadata file cannot be read
     * @implNote A {@code .hg} without {@code requires} but with {@code 00changelog.i} is accepted as having no requirements.
     *     With {@code share-safe}, the requirements of {@code store/requires} of the store owner are merged with the
     *     repository's own.
     */
    public static RepoLayout open(Path root) throws IOException {
        Path hg = root.resolve(".hg");
        if (!Files.isDirectory(hg)) {
            throw new RepoFormatException(HgErrorKind.NOT_A_REPOSITORY, "not a repository");
        }
        Path reqFile = hg.resolve("requires");
        SortedSet<String> own;
        if (Files.exists(reqFile)) {
            own = parseRequires(read(reqFile), ".hg/requires");
        } else if (Files.exists(hg.resolve("00changelog.i"))) {
            own = new TreeSet<>();
        } else {
            // a half-created .hg (no requires and no changelog) is not a repository
            throw new RepoFormatException(HgErrorKind.NOT_A_REPOSITORY, "not a repository: .hg is incomplete");
        }
        boolean isShare = own.contains("shared") || own.contains("relshared");
        Path storeOwner = hg;
        if (isShare) {
            storeOwner = shareSource(hg, own);
        }
        SortedSet<String> all = new TreeSet<>(own);
        if (own.contains("share-safe")) {
            all.addAll(parseRequires(readStoreRequires(storeOwner), ".hg/store/requires"));
        }
        SortedSet<String> unknown = new TreeSet<>();
        for (String r : all) {
            if (!SUPPORTED.contains(r)) {
                unknown.add(r);
            }
        }
        if (!unknown.isEmpty()) {
            throw new RepoFormatException(HgErrorKind.UNSUPPORTED_REQUIREMENT,
                    "repository requires features unknown to this Mercurial: " + String.join(" ", unknown));
        }
        Path storeDir = all.contains("store") ? storeOwner.resolve("store") : storeOwner;
        return new RepoLayout(root, hg, storeDir, storeOwner, all, isShare);
    }

    private static byte[] readStoreRequires(Path owner) throws IOException {
        try {
            return Files.readAllBytes(owner.resolve("store/requires"));
        } catch (NoSuchFileException e) {
            throw new RepoFormatException(HgErrorKind.CORRUPT, ".hg/store/requires is missing", e);
        }
    }

    private static byte[] read(Path file) throws IOException {
        try {
            return Files.readAllBytes(file);
        } catch (IOException e) {
            throw new RepoFormatException(HgErrorKind.IO, "cannot read repository metadata", e);
        }
    }

    /**
     * Follows {@code sharedpath} once and returns the {@code .hg} of the share source.
     *
     * @implNote A relative path is accepted only with {@code relshared} and is resolved against this {@code .hg}. The
     *     source must be a directory, must not itself be a share, and must agree with this repository on
     *     {@code share-safe}.
     */
    private static Path shareSource(Path hg, Set<String> own) throws IOException {
        Path sp = hg.resolve("sharedpath");
        if (!Files.isRegularFile(sp)) {
            throw new RepoFormatException(HgErrorKind.CORRUPT, ".hg/sharedpath is missing");
        }
        String text = new String(read(sp), StandardCharsets.UTF_8);
        // Mercurial 7.2 strips any number of trailing newlines; spaces, tabs and CR stay in the path.
        while (text.endsWith("\n")) {
            text = text.substring(0, text.length() - 1);
        }
        Path src;
        try {
            src = Path.of(text);
        } catch (InvalidPathException e) {
            throw new RepoFormatException(HgErrorKind.CORRUPT, ".hg/sharedpath is not a valid path", e);
        }
        if (!src.isAbsolute()) {
            if (!own.contains("relshared")) {
                throw new RepoFormatException(HgErrorKind.CORRUPT,
                        ".hg/sharedpath is relative but the repository is not relshared");
            }
            src = hg.resolve(src).normalize();
        }
        if (!Files.isDirectory(src)) {
            throw new RepoFormatException(HgErrorKind.CORRUPT, ".hg/sharedpath points to nonexistent directory");
        }
        // follow only once: a source that is itself a share is an error
        SortedSet<String> srcReq = Files.exists(src.resolve("requires"))
                ? parseRequires(read(src.resolve("requires")), ".hg/requires")
                : new TreeSet<>();
        if (srcReq.contains("shared") || srcReq.contains("relshared")) {
            throw new RepoFormatException(HgErrorKind.CORRUPT,
                    ".hg/sharedpath points to a repository that is itself a share");
        }
        boolean srcSafe = srcReq.contains("share-safe");
        boolean ownSafe = own.contains("share-safe");
        if (srcSafe && !ownSafe) {
            throw new RepoFormatException(HgErrorKind.UNSUPPORTED_REQUIREMENT,
                    "version mismatch: source uses share-safe functionality while the current share does not");
        }
        if (!srcSafe && ownSafe) {
            throw new RepoFormatException(HgErrorKind.UNSUPPORTED_REQUIREMENT,
                    "share source does not support share-safe requirement");
        }
        return src;
    }

    /**
     * Parses {@code requires} content: one name per line, bytes kept as ISO-8859-1 characters.
     *
     * @param data the file content
     * @param label the file name used in the error message
     * @return the sorted set of names
     * @throws RepoFormatException with {@link HgErrorKind#CORRUPT} when a line is empty or does not start with an ASCII
     *     letter or digit
     * @implNote A trailing {@code \r} is removed from each line. A missing final newline is accepted, and an empty line,
     *     including one produced by a doubled newline, is corrupt.
     */
    static SortedSet<String> parseRequires(byte[] data, String label) throws RepoFormatException {
        String text = new String(data, StandardCharsets.ISO_8859_1);
        SortedSet<String> out = new TreeSet<>();
        int start = 0;
        while (start < text.length()) {
            int nl = text.indexOf('\n', start);
            int end = nl < 0 ? text.length() : nl;
            String line = text.substring(start, end);
            if (line.endsWith("\r")) {
                line = line.substring(0, line.length() - 1);
            }
            if (line.isEmpty() || !isAlnum(line.charAt(0))) {
                throw new RepoFormatException(HgErrorKind.CORRUPT, label + " file is corrupt");
            }
            out.add(line);
            start = end + 1;
        }
        return out;
    }

    private static boolean isAlnum(char c) {
        return c >= '0' && c <= '9' || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z';
    }

    /**
     * Records in this open layout that a requirement was added to the file, so that handles opened earlier see the new
     * set after a pull or unbundle first adds {@code lfs} or {@code largefiles}. Only {@link RequirementsFile#add} calls
     * this.
     */
    synchronized void noteRequirementAdded(String requirement) {
        if (!requirements.contains(requirement)) {
            SortedSet<String> next = new TreeSet<>(requirements);
            next.add(requirement);
            requirements = Collections.unmodifiableSortedSet(next);
        }
    }

    /**
     * Replaces the whole requirement set, when a stream clone adapts the format requirements to the received files and
     * when it rolls back. Callers must not change {@code store}, {@code fncache} or {@code dotencode}, because the
     * {@link StoreLayout} is not recomputed.
     */
    synchronized void setRequirements(Set<String> next) {
        this.requirements = Collections.unmodifiableSortedSet(new TreeSet<>(next));
    }

    /**
     * Re-reads the {@code lfs} and {@code largefiles} requirements, which another open resource (such as a server request)
     * or Mercurial may have added since this layout was opened.
     *
     * <p>Called whenever derived data is built, so that newly read revisions are not interpreted with an outdated
     * requirement set. Format requirements are not re-read.
     *
     * @throws IOException on I/O failure while reading the requirements file
     * @apiNote Only adds names; a missing file is ignored. The file read is {@code store/requires} of the store owner
     *     with {@code share-safe}, otherwise this repository's {@code requires}.
     */
    public void noteObjectRequirements() throws IOException {
        Path file = has("share-safe") ? storeOwnerHg.resolve("store/requires") : hgDir.resolve("requires");
        String text;
        try {
            text = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
        } catch (NoSuchFileException e) {
            return;
        }
        for (String line : text.split("\r?\n")) {
            if (line.equals("lfs") || line.equals("largefiles")) {
                noteRequirementAdded(line);
            }
        }
    }

    /**
     * Returns the merged requirement names.
     *
     * @return an unmodifiable sorted snapshot
     */
    public SortedSet<String> requirements() {
        return requirements;
    }

    /**
     * Returns the repository root.
     *
     * @return the working-copy directory that contains {@code .hg}
     */
    public Path root() {
        return root;
    }

    /**
     * Returns the {@code .hg} directory of the opened repository itself.
     *
     * @return the {@code .hg} path
     */
    public Path hgDir() {
        return hgDir;
    }

    /**
     * Returns the store directory; for a share, the source repository's store.
     *
     * @return the store path ({@code .hg} itself without the {@code store} requirement)
     */
    public Path storeDir() {
        return storeDir;
    }

    /**
     * Returns the {@code .hg} of the repository that owns the store, {@code largefiles} and {@code lfs} data.
     *
     * @return the source's {@code .hg} for a share, otherwise {@link #hgDir()}
     */
    public Path storeOwnerHgDir() {
        return storeOwnerHg;
    }

    /**
     * Returns how store file names are built.
     *
     * @return the layout decided at open time
     */
    public StoreLayout storeLayout() {
        return storeLayout;
    }

    /**
     * Tells whether this repository is a share.
     *
     * @return {@code true} with the {@code shared} or {@code relshared} requirement
     */
    public boolean isShared() {
        return shared;
    }

    /**
     * Tells whether this share keeps its bookmarks in the source repository: {@code .hg/shared} lists {@code bookmarks}.
     *
     * @return {@code true} for such a share; {@code false} for a non-share or a missing {@code shared} file
     * @throws IOException on I/O failure while reading {@code .hg/shared}
     */
    public boolean sharesBookmarksWithSource() throws IOException {
        if (!shared) {
            return false;
        }
        try {
            String text = Files.readString(hgDir().resolve("shared"), StandardCharsets.ISO_8859_1);
            return Arrays.asList(text.split("\r\n|\r|\n")).contains("bookmarks");
        } catch (NoSuchFileException e) {
            return false;
        }
    }

    /**
     * Tells whether a requirement is present.
     *
     * @param requirement the requirement name
     * @return {@code true} when the current snapshot contains it
     */
    public boolean has(String requirement) {
        return requirements.contains(requirement);
    }
}
