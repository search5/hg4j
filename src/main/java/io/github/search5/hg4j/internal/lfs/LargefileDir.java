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

import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.config.EffectiveConfig;
import java.nio.file.Path;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The largefiles object folder ({@code <.hg>/largefiles}). Objects sit directly in the folder and are named by the SHA-1 of
 * their content (40 lower-case hex digits). Other entries of that folder, such as {@code dirstate}, belong to the working copy
 * and are never touched. The rules for storing and verifying are in {@link ObjectDir}.
 */
public final class LargefileDir extends ObjectDir {
    private LargefileDir(Path root) {
        super(root);
    }

    /**
     * Returns the largefiles folder of a repository.
     *
     * @param layout repository layout
     * @return the folder, always {@code .hg/largefiles}; for a shared repository it is the one of the source
     */
    public static LargefileDir of(RepoLayout layout) {
        return new LargefileDir(layout.storeOwnerHgDir().resolve("largefiles"));
    }

    /**
     * Wraps an existing folder.
     *
     * @param dir folder holding the objects
     * @return the directory object
     */
    public static LargefileDir at(Path dir) {
        return new LargefileDir(dir);
    }

    /**
     * Returns the largefiles user cache.
     *
     * @param config effective configuration
     * @param environment process environment, for expanding {@code ~}
     * @return the cache, or {@code null} when {@code largefiles.usercache} is not set to a usable path
     * @apiNote The server default is no cache: it exists only when {@code largefiles.usercache} names a path. The default
     *     folders ({@code $XDG_CACHE_HOME/largefiles}, {@code ~/.cache/largefiles}) are neither read nor written.
     */
    public static @Nullable LargefileDir userCache(EffectiveConfig config, Map<String, String> environment) {
        Path p = CachePath.resolve(config.get("largefiles", "usercache"), environment);
        return p == null ? null : at(p);
    }

    /**
     * Checks the hash name form (40 lower-case hex digits); also used to validate a name before it goes into a path or URL.
     *
     * @param s text to check
     * @return {@code true} if the text is a well-formed hash name
     */
    public static boolean isHash(String s) {
        if (s.length() != 40) {
            return false;
        }
        for (int i = 0; i < 40; i++) {
            char c = s.charAt(i);
            if (!(c >= '0' && c <= '9' || c >= 'a' && c <= 'f')) {
                return false;
            }
        }
        return true;
    }

    @Override
    boolean validName(String name) {
        return isHash(name);
    }

    @Override
    String algorithm() {
        return "SHA-1";
    }

    @Override
    Path locate(String hash) {
        return root().resolve(hash);
    }
}
