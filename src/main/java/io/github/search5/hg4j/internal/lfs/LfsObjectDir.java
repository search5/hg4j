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
package io.github.search5.hg4j.internal.lfs;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.internal.config.EffectiveConfig;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import io.github.search5.hg4j.internal.store.RepoLayout;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * An LFS object folder: {@code <store folder>/lfs/objects} of a repository, or the user cache. An object is stored as
 * {@code <first 2 digits>/<remaining 62 digits>}, and its name is the SHA-256 of the content (64 lower-case hex digits). The
 * rules for storing and verifying are in {@link ObjectDir}.
 */
public final class LfsObjectDir extends ObjectDir {
    /**
     * Where an object was found and its state.
     *
     * @param dir folder that holds the file
     * @param file path of the object file (the repository path when absent)
     * @param state result of the hash check
     * @param fromCache whether the file was found in the user cache
     */
    public record Located(LfsObjectDir dir, Path file, ObjectState state, boolean fromCache) {}

    private LfsObjectDir(Path root) {
        super(root);
    }

    private LfsObjectDir(Path root, Path storeDir) {
        super(root, storeDir);
    }

    /**
     * Returns the object folder of a repository.
     *
     * @param layout repository layout
     * @return {@code .hg/store/lfs/objects} when the repository has a store, otherwise {@code .hg/lfs/objects}; for a shared
     *     repository the folder of the source
     * @apiNote Newly created folders and files take their permissions from the store folder.
     */
    public static LfsObjectDir of(RepoLayout layout) {
        return new LfsObjectDir(layout.storeDir().resolve("lfs").resolve("objects"), layout.storeDir());
    }

    /**
     * Wraps an existing folder.
     *
     * @param objectsDir folder holding the objects
     * @return the directory object
     */
    public static LfsObjectDir at(Path objectsDir) {
        return new LfsObjectDir(objectsDir);
    }

    /**
     * Returns the user cache folder.
     *
     * @param config effective configuration
     * @param environment process environment ({@code HOME}, {@code XDG_CACHE_HOME})
     * @return the cache, or {@code null} when it is disabled or no usable folder results
     * @throws RepoFormatException of kind {@link HgErrorKind#CONFIG} if the boolean setting is malformed
     * @apiNote The server default is off: a cache exists only when {@code experimental.lfs.disableusercache=false} is set. The
     *     folder is {@code lfs.usercache} (leading {@code ~} expanded, absolute paths only; see {@link CachePath}), else
     *     {@code $XDG_CACHE_HOME/lfs}, else {@code $HOME/.cache/lfs}.
     */
    public static @Nullable LfsObjectDir userCache(EffectiveConfig config, Map<String, String> environment)
            throws RepoFormatException {
        boolean disabled;
        try {
            disabled = config.getBoolean("experimental", "lfs.disableusercache", true);
        } catch (HgRepositoryException e) {
            throw new RepoFormatException(HgErrorKind.CONFIG, e.getMessage());
        }
        if (disabled) {
            return null;
        }
        String configured = config.get("lfs", "usercache");
        if (configured != null) {
            Path p = CachePath.resolve(configured, environment);
            return p == null ? null : at(p); // a configured value never falls back to the default folders (empty and relative values mean no cache)
        }
        String xdg = environment.get("XDG_CACHE_HOME");
        if (xdg != null && !xdg.isEmpty()) {
            return at(Path.of(xdg).resolve("lfs"));
        }
        String home = environment.get("HOME");
        if (home != null && !home.isEmpty()) {
            return at(Path.of(home).resolve(".cache").resolve("lfs"));
        }
        return null;
    }

    /**
     * Finds an object for a read request.
     *
     * @param repo repository object folder
     * @param cache user cache, or {@code null}
     * @param oid object id
     * @return the repository file if the name exists there (a wrong hash does not fall through to the cache), else the cache
     *     file, else an {@code ABSENT} result pointing at the repository path
     * @throws IOException if a file cannot be read for the hash check
     * @apiNote Nothing is written to the repository; a cache hit does not create a link.
     */
    public static Located locate(LfsObjectDir repo, @Nullable LfsObjectDir cache, String oid) throws IOException {
        Path inRepo = repo.path(oid);
        if (Files.exists(inRepo)) {
            return new Located(repo, inRepo, repo.check(oid), false);
        }
        if (cache != null) {
            Path inCache = cache.path(oid);
            if (Files.exists(inCache)) {
                return new Located(cache, inCache, cache.check(oid), true);
            }
        }
        return new Located(repo, inRepo, ObjectState.ABSENT, false);
    }

    @Override
    boolean validName(String name) {
        return LfsPointer.isOid(name);
    }

    @Override
    String algorithm() {
        return "SHA-256";
    }

    @Override
    Path locate(String oid) {
        return root().resolve(oid.substring(0, 2)).resolve(oid.substring(2));
    }
}
