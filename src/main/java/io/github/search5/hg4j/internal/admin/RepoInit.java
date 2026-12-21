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
package io.github.search5.hg4j.internal.admin;

import io.github.search5.hg4j.HgConfig;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.config.ConfigValues;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import org.jspecify.annotations.Nullable;

/**
 * Creates an empty repository. All file system writes of an init happen here, and on failure only what this call created is
 * removed again. Stateless and thread-safe.
 *
 * @apiNote Errors are {@link RepoFormatException}s whose messages never contain a path. An existing {@code .hg} (even a
 *     link) gives {@code ALREADY_EXISTS}; an unfit combination of options or an unsupported format gives
 *     {@code UNSUPPORTED_OPTION}; an invalid boolean setting gives {@code CONFIG}; every other failure gives {@code IO}.
 *     Unsupported formats ({@code treemanifest}, revlog v2, changelog v2, archived phase, copies side data, revlog
 *     compression {@code none}) are refused instead of silently ignored, as they would produce a repository this library
 *     cannot serve.
 * @implNote {@code .hg/requires} is written last, in a temporary file that is then moved into place atomically, so a crashed
 *     init never leaves a half-written requirements file (which would be read as a different format). A crash can therefore
 *     leave a {@code .hg} without {@code requires}, which is not a repository. With the store layout, a fixed 57-byte dummy
 *     {@code 00changelog.i} is written so that old clients that do not understand the store layout cannot use the repository.
 *     The requirement set is split between {@code .hg/requires} and {@code .hg/store/requires} only for {@code share-safe}.
 */
public final class RepoInit {
    private RepoInit() {}

    /**
     * The format to create. The flags map to the repository requirements and are expected to fit together: no fncache,
     * dotencode, share-safe or bookmarks-in-store without a store, no dotencode without fncache, no sparse revlog without
     * general delta.
     *
     * @param useStore use the {@code store} layout
     * @param useFncache record store file names in {@code fncache}
     * @param dotencode encode leading dots and spaces in store file names
     * @param generaldelta use general delta
     * @param sparseRevlog use sparse revlog
     * @param zstd compress revlog data with zstd instead of zlib
     * @param nodemap use a persistent nodemap
     * @param dirstateV2 use dirstate v2
     * @param dirstateTrackedHint maintain the dirstate tracked hint file
     * @param shareSafe keep a separate {@code store/requires} (share-safe)
     * @param bookmarksInStore keep bookmarks in the store
     * @param deltaInfoFlags store delta information in revlog flags
     * @param internalPhase keep phases internally
     */
    public record Spec(boolean useStore, boolean useFncache, boolean dotencode, boolean generaldelta, boolean sparseRevlog,
            boolean zstd, boolean nodemap, boolean dirstateV2, boolean dirstateTrackedHint, boolean shareSafe,
            boolean bookmarksInStore, boolean deltaInfoFlags, boolean internalPhase) {}

    /** Fixed 57-byte changelog that keeps clients which only know the old layout from using the repository. */
    private static final byte[] DUMMY_CHANGELOG = concat(new byte[] {0, 0, (byte) 0xff, (byte) 0xff},
            " dummy changelog to prevent using the old repo layout".getBytes(StandardCharsets.US_ASCII));

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] r = new byte[a.length + b.length];
        System.arraycopy(a, 0, r, 0, a.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }

    private static boolean bool(HgConfig c, String name, boolean def) throws RepoFormatException {
        String v = c.get("format", name);
        return v == null ? def : ConfigValues.parseBool("format", name, v);
    }

    /** A boolean setting that would enable a format this library does not support. As observed in Mercurial 7.2, a value that is not a boolean (including an empty one) is a configuration error and a true value is refused as unsupported. */
    private static void heldBool(HgConfig c, String section, String name, String what) throws RepoFormatException {
        String v = c.get(section, name);
        if (v != null && ConfigValues.parseBool(section, name, v)) {
            throw new RepoFormatException(HgErrorKind.UNSUPPORTED_OPTION, what + " is not supported");
        }
    }

    /**
     * A keyword setting that would enable an unsupported format. As observed in Mercurial 7.2, only the keyword
     * {@code enable-unstable-format-and-corrupt-my-data} enables it (and is refused as unsupported here); any other value
     * ({@code yes}, a bogus word, an empty value) does nothing.
     */
    private static void heldMagic(HgConfig c, String section, String name, String what) throws RepoFormatException {
        if ("enable-unstable-format-and-corrupt-my-data".equals(c.get(section, name))) {
            throw new RepoFormatException(HgErrorKind.UNSUPPORTED_OPTION, what + " is not supported");
        }
    }

    /**
     * Builds the format from the {@code format.*} settings.
     *
     * @param c the configuration
     * @return the format to create
     * @throws RepoFormatException with {@code CONFIG} for an invalid boolean or when {@code format.revlog-compression} names
     *     no available engine, and {@code UNSUPPORTED_OPTION} for an unsupported format
     * @apiNote Dependent options follow Mercurial 7.2: switching {@code store} off also switches off {@code fncache},
     *     {@code dotencode}, {@code share-safe} and {@code bookmarks-in-store}, switching {@code fncache} off switches off
     *     {@code dotencode}, and switching {@code generaldelta} off switches off {@code sparserevlog}. The exception is an
     *     explicit {@code format.sparse-revlog=true}, which also enables {@code generaldelta} even when
     *     {@code usegeneraldelta=no}. The first of {@code zstd} and {@code zlib} found in {@code revlog-compression} wins;
     *     the default is zstd.
     */
    public static Spec specFrom(HgConfig c) throws RepoFormatException {
        boolean store = bool(c, "usestore", true);
        boolean fncache = bool(c, "usefncache", true);
        boolean dotencode = bool(c, "dotencode", true);
        boolean generaldelta = bool(c, "usegeneraldelta", true);
        boolean sparse = bool(c, "sparse-revlog", true);
        if (sparse && c.get("format", "sparse-revlog") != null) {
            generaldelta = true; // Mercurial 7.2: an explicit sparse-revlog=true enables generaldelta even with usegeneraldelta=no
        }
        boolean shareSafe = bool(c, "use-share-safe", true);
        boolean nodemap = bool(c, "use-persistent-nodemap", false);
        boolean dirstateV2 = bool(c, "use-dirstate-v2", false);
        boolean hint = bool(c, "use-dirstate-tracked-hint", false);
        boolean bookmarks = bool(c, "bookmarks-in-store", false);
        boolean deltaInfo = bool(c, "use-delta-info-flags", false);
        boolean internalPhase = bool(c, "use-internal-phase", false);
        heldBool(c, "experimental", "treemanifest", "treemanifest");
        heldMagic(c, "experimental", "revlogv2", "revlog v2");
        heldBool(c, "format", "exp-archived-phase", "archived phase");
        heldMagic(c, "format", "exp-use-changelog-v2", "changelog v2");
        heldBool(c, "format", "exp-use-copies-side-data-changeset", "copies side data");
        String compression = c.get("format", "revlog-compression");
        boolean zstd = true;
        boolean chosen = compression == null;
        if (compression != null) {
            for (String name : ConfigValues.parseList(compression)) {
                if (name.equals("zstd") || name.equals("zlib")) {
                    zstd = name.equals("zstd");
                    chosen = true;
                    break;
                }
                if (name.equals("none")) {
                    throw new RepoFormatException(HgErrorKind.UNSUPPORTED_OPTION, "revlog compression none is not supported");
                }
            }
        }
        if (!chosen) {
            throw new RepoFormatException(HgErrorKind.CONFIG, "format.revlog-compression names no available compression engine");
        }
        if (!store) {
            fncache = false;
            dotencode = false;
            shareSafe = false;
            bookmarks = false;
        }
        if (!fncache) {
            dotencode = false;
        }
        if (!generaldelta) {
            sparse = false;
        }
        return new Spec(store, fncache, dotencode, generaldelta, sparse, zstd, nodemap, dirstateV2, hint, shareSafe, bookmarks,
                deltaInfo, internalPhase);
    }

    /** Refuses combinations of flags that do not fit together. */
    private static void check(Spec s) throws RepoFormatException {
        boolean bad = !s.useStore() && (s.useFncache() || s.dotencode() || s.shareSafe() || s.bookmarksInStore())
                || !s.useFncache() && s.dotencode() || !s.generaldelta() && s.sparseRevlog();
        if (bad) {
            throw new RepoFormatException(HgErrorKind.UNSUPPORTED_OPTION, "the format options do not fit together");
        }
    }

    /** Splits the requirements into the {@code .hg/requires} part and the {@code store/requires} part; without share-safe, everything is in the first and the second is empty. */
    static List<TreeSet<String>> requirements(Spec s) {
        TreeSet<String> working = new TreeSet<>();
        TreeSet<String> store = new TreeSet<>();
        store.add("revlogv1");
        if (s.useStore()) {
            store.add("store");
        }
        if (s.useFncache()) {
            store.add("fncache");
        }
        if (s.dotencode()) {
            store.add("dotencode");
        }
        if (s.generaldelta()) {
            store.add("generaldelta");
        }
        if (s.sparseRevlog()) {
            store.add("sparserevlog");
        }
        if (s.zstd()) {
            store.add("revlog-compression-zstd");
        }
        if (s.nodemap()) {
            store.add("persistent-nodemap");
        }
        if (s.bookmarksInStore()) {
            store.add("bookmarksinstore");
        }
        if (s.deltaInfoFlags()) {
            store.add("delta-info-revlog");
        }
        if (s.internalPhase()) {
            store.add("internal-phase-2");
        }
        if (s.dirstateV2()) {
            working.add("dirstate-v2");
        }
        if (s.dirstateTrackedHint()) {
            working.add("dirstate-tracked-key-v1");
        }
        if (s.shareSafe()) {
            working.add("share-safe");
            return List.of(working, store);
        }
        working.addAll(store);
        return List.of(working, new TreeSet<>());
    }

    private static byte[] lines(TreeSet<String> set) {
        StringBuilder sb = new StringBuilder();
        for (String r : set) {
            sb.append(r).append('\n');
        }
        return sb.toString().getBytes(StandardCharsets.US_ASCII);
    }

    /**
     * Creates the repository. A destination that is a link to a folder is followed. Missing parent folders are created.
     *
     * @param destination the folder that will contain {@code .hg}
     * @param spec the format
     * @return what was created, for {@link #discard}
     * @throws RepoFormatException with {@code ALREADY_EXISTS} when {@code .hg} exists (links included), {@code UNSUPPORTED_OPTION}
     *     when the options do not fit together, otherwise {@code IO}; on failure the {@code .hg} and the folders created by
     *     this call are removed first
     * @throws IOException for I/O errors that are not mapped
     */
    public static Created create(Path destination, Spec spec) throws IOException {
        return create(destination, spec, step -> { });
    }

    /**
     * What {@link #create} made.
     *
     * @param hg the repository's {@code .hg} folder
     * @param folders folders created by this call, shallowest first; folders that existed before are not listed
     */
    public record Created(Path hg, List<Path> folders) {}

    /**
     * Same as {@link #create(Path, Spec)}. {@code before} is called with the name of each file just before it is put in place
     * in {@code .hg}; a hook that throws an {@link Error} stops without cleanup and leaves the same state as an init whose
     * process died.
     */
    static Created create(Path destination, Spec spec, java.util.function.Consumer<String> before) throws IOException {
        check(spec);
        Path base = followLinks(destination.toAbsolutePath().normalize());
        if (Files.exists(base, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(base)) {
            throw new RepoFormatException(HgErrorKind.IO, "the destination is not a folder");
        }
        Path hg = base.resolve(".hg");
        if (Files.exists(hg, LinkOption.NOFOLLOW_LINKS)) {
            throw new RepoFormatException(HgErrorKind.ALREADY_EXISTS, "repository already exists");
        }
        List<Path> createdDirs = new ArrayList<>();
        boolean hgMade = false;
        try {
            createParents(base, createdDirs);
            Files.createDirectory(hg);
            hgMade = true;
            if (spec.useStore()) {
                Files.createDirectory(hg.resolve("store"));
            }
            List<TreeSet<String>> reqs = requirements(spec);
            if (spec.shareSafe()) {
                before.accept("store/requires");
                writeNew(hg.resolve("store").resolve("requires"), lines(reqs.get(1)));
            }
            if (spec.useStore()) {
                before.accept("00changelog.i");
                writeNew(hg.resolve("00changelog.i"), DUMMY_CHANGELOG);
            }
            // requires comes last and must appear complete in one step: a half-written requirements file would be read as another format
            Path pending = hg.resolve("requires.new");
            writeNew(pending, lines(reqs.get(0)));
            before.accept("requires");
            Files.move(pending, hg.resolve("requires"), StandardCopyOption.ATOMIC_MOVE);
            return new Created(hg, List.copyOf(createdDirs));
        } catch (FileAlreadyExistsException e) {
            if (!hgMade) {
                cleanup(null, createdDirs);
                throw new RepoFormatException(HgErrorKind.ALREADY_EXISTS, "repository already exists");
            }
            cleanup(hg, createdDirs);
            throw new RepoFormatException(HgErrorKind.IO, "cannot create the repository");
        } catch (IOException | RuntimeException e) {
            cleanup(hgMade ? hg : null, createdDirs);
            if (e instanceof AccessDeniedException) {
                throw new RepoFormatException(HgErrorKind.IO, "permission denied");
            }
            if (e instanceof RepoFormatException r) {
                throw r;
            }
            throw new RepoFormatException(HgErrorKind.IO, "cannot create the repository");
        }
    }

    /**
     * Removes what {@link #create} just made, for example when writing the configuration right after creation failed.
     * Folders that existed before are not touched.
     *
     * @param created the result of {@link #create}
     */
    public static void discard(Created created) {
        cleanup(created.hg(), created.folders());
    }

    private static void writeNew(Path file, byte[] content) throws IOException {
        Files.write(file, content, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    }


    /** Follows a link chain (at most 40 steps) and returns the final name; for a dangling link, the name of its target. */
    private static Path followLinks(Path p) throws IOException {
        Path cur = p;
        for (int i = 0; i < 40 && Files.isSymbolicLink(cur); i++) {
            Path target = Files.readSymbolicLink(cur);
            cur = cur.resolveSibling(target).normalize();
        }
        if (Files.isSymbolicLink(cur)) {
            throw new RepoFormatException(HgErrorKind.IO, "too many levels of links");
        }
        return cur;
    }

    private static void createParents(Path dir, List<Path> created) throws IOException {
        List<Path> missing = new ArrayList<>();
        for (Path p = dir; p != null && !Files.exists(p, LinkOption.NOFOLLOW_LINKS); p = p.getParent()) {
            missing.add(0, p);
        }
        for (Path p : missing) {
            try {
                Files.createDirectory(p);
                created.add(p);
            } catch (FileAlreadyExistsException e) {
                if (!Files.isDirectory(p)) {
                    throw e;
                }
            }
        }
    }

    /** Deletes the {@code .hg} this call made (nothing else) and then the folders it created, deepest first. */
    private static void cleanup(@Nullable Path hg, List<Path> createdDirs) {
        if (hg != null) {
            deleteTree(hg);
        }
        for (int i = createdDirs.size() - 1; i >= 0; i--) {
            try {
                Files.deleteIfExists(createdDirs.get(i));
            } catch (IOException e) {
                // leftovers are cleaned when the application retries
            }
        }
    }

    private static void deleteTree(Path root) {
        try {
            if (Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
                try (var s = Files.newDirectoryStream(root)) {
                    for (Path c : s) {
                        deleteTree(c);
                    }
                }
            }
            Files.deleteIfExists(root);
        } catch (NoSuchFileException e) {
            // already gone
        } catch (IOException e) {
            // what cannot be deleted stays; the causing error reaches the application first
        }
    }
}
