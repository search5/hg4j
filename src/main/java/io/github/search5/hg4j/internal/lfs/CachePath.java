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

import java.nio.file.Path;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Turns the user-cache setting ({@code lfs.usercache}, {@code largefiles.usercache}) into a folder.
 *
 * @implNote Follows Mercurial 7.2: only a leading {@code ~} is expanded to {@code HOME} ({@code $VAR} is not expanded), and
 *     the cache is not used when the expanded value is not an absolute path (a relative path or an empty value). Another
 *     user's home ({@code ~user}) would need an operating system account lookup, which is not supported; it is treated as no
 *     cache.
 */
final class CachePath {
    private CachePath() {}

    /** Returns the cache folder, or {@code null} if the value is not usable (empty, relative, or {@code ~} without {@code HOME}). */
    static @Nullable Path resolve(@Nullable String configured, Map<String, String> environment) {
        if (configured == null || configured.isEmpty()) {
            return null;
        }
        String v = configured;
        if (v.equals("~") || v.startsWith("~/")) {
            String home = environment.get("HOME");
            if (home == null || home.isEmpty()) {
                return null;
            }
            v = home + v.substring(1);
        }
        Path p = Path.of(v);
        return p.isAbsolute() ? p : null;
    }
}
