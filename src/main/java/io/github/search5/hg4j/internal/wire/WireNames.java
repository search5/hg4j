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
package io.github.search5.hg4j.internal.wire;

import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Classifies wire command names: the 25 known names, the 3 that write, and the 4 that exist only with largefiles. The
 * classification does not depend on the repository configuration.
 */
public final class WireNames {
    private static final Set<String> KNOWN = Set.of("hello", "capabilities", "heads", "branchmap", "lookup", "known", "between",
            "branches", "listkeys", "pushkey", "getbundle", "changegroup", "changegroupsubset", "stream_out", "clonebundles",
            "clonebundles_manifest", "get_cached_bundle_inline", "batch", "protocaps", "debugwireargs", "unbundle", "lheads",
            "statlfile", "getlfile", "putlfile", "branchmaptns", "tns_heads");
    private static final Set<String> TOPICS = Set.of("branchmaptns", "tns_heads");
    private static final Set<String> WRITES = Set.of("pushkey", "unbundle", "putlfile");
    private static final Set<String> LARGEFILES = Set.of("lheads", "statlfile", "getlfile", "putlfile");

    private WireNames() {}

    /**
     * Tells whether {@code command} is a known command name. The match is exact: case matters, surrounding blanks and {@code null} give {@code false}.
     *
     * @param command the name, may be {@code null}
     * @return {@code true} for a known name
     */
    public static boolean isKnown(@Nullable String command) {
        return command != null && KNOWN.contains(command);
    }

    /**
     * Tells whether the command writes to the repository and so needs push permission: only {@code pushkey}, {@code unbundle} and {@code putlfile}.
     *
     * @param command the name, may be {@code null}
     * @return {@code true} for a writing command
     */
    public static boolean requiresPush(@Nullable String command) {
        return command != null && WRITES.contains(command);
    }

    /**
     * Tells whether the command exists only when the application switched topic support on ({@code topicSupport}).
     *
     * @param command the command name
     * @return {@code true} for {@code branchmaptns} and {@code tns_heads}
     */
    public static boolean topicOnly(String command) {
        return TOPICS.contains(command);
    }

    /**
     * Tells whether the command is offered only by a repository with largefiles enabled ({@code lheads}, {@code statlfile}, {@code getlfile}, {@code putlfile}).
     *
     * @param command the name
     * @return {@code true} for a largefiles-only command
     */
    public static boolean largefilesOnly(String command) {
        return LARGEFILES.contains(command);
    }
}
