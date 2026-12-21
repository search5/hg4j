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
package io.github.search5.hg4j.internal.config;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Interprets the {@code [extensions]} section.
 *
 * <p>Python extensions are never run. Only the names that the server implements ({@link #SUPPORTED}) are enabled; an unknown
 * name, or a value that is a file path, counts as an extension that could not be loaded: a warning is recorded and processing
 * continues.
 *
 * @apiNote If the extension has {@code extensions.<name>:required} (or {@code extensions.*:required}) set to true and cannot be
 *     loaded, opening the repository fails with kind {@code CONFIG}.
 */
public final class Extensions {
    /** The extensions that the server implements. */
    public static final Set<String> SUPPORTED = Set.of("lfs", "largefiles", "clonebundles");

    private static final String SECTION = "extensions";
    private static final String REQUIRED_SUFFIX = ":required";
    private static final String ALIAS_PREFIX = "hgext.";

    private Extensions() {}

    /**
     * The outcome of resolving {@code [extensions]}.
     *
     * @param enabled the enabled extension names
     * @param warnings the warning texts for extensions that could not be loaded
     * @param failed the names of those extensions, in the order of the warnings
     */
    public record State(Set<String> enabled, List<String> warnings, List<String> failed) {
        /**
         * Tells whether an extension is enabled.
         *
         * @param name the extension name
         * @return true when enabled
         */
        public boolean isEnabled(String name) {
            return enabled.contains(name);
        }
    }

    /**
     * Tells whether an extension is active for a repository: its name is in the requirements, or the configuration enables it.
     *
     * @param name the extension name
     * @param requirements the repository requirements; a name present here (for example {@code lfs}) is on even without a setting
     * @param config the effective configuration
     * @return true when on; false when the configuration cannot be resolved
     */
    public static boolean isOn(String name, Set<String> requirements, ConfigSet config) {
        if (requirements.contains(name)) {
            return true;
        }
        try {
            return resolve(config).isEnabled(name);
        } catch (RepoFormatException e) {
            return false;
        }
    }

    /**
     * Resolves the {@code [extensions]} section.
     *
     * @param config the effective configuration
     * @return the enabled names and the warnings
     * @throws RepoFormatException with kind {@code CONFIG} when a required extension cannot be loaded or a {@code :required} value is malformed
     * @implNote Entries are grouped by extension name; the alias {@code hgext.<name>} is the same extension. A value starting
     *     with {@code !} disables, a blank value selects the built-in module, any other value is a path. The {@code :required}
     *     keys are sub-settings and not extensions themselves.
     */
    public static State resolve(ConfigSet config) throws RepoFormatException {
        Map<String, List<String>> values = new LinkedHashMap<>();
        for (String key : config.names(SECTION)) {
            if (key.endsWith(REQUIRED_SUFFIX)) {
                continue; // sub-setting, not an extension
            }
            String base = key.startsWith(ALIAS_PREFIX) ? key.substring(ALIAS_PREFIX.length()) : key;
            values.computeIfAbsent(base, k -> new ArrayList<>()).add(config.get(SECTION, key));
        }
        Set<String> enabled = new LinkedHashSet<>();
        List<String> warnings = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        for (Map.Entry<String, List<String>> e : values.entrySet()) {
            String name = e.getKey();
            boolean builtin = false;
            boolean path = false;
            for (String v : e.getValue()) {
                if (v.startsWith("!")) {
                    continue;
                }
                if (v.isBlank()) {
                    builtin = true;
                } else {
                    path = true;
                }
            }
            if (!builtin && !path) {
                continue; // all disabled
            }
            if (builtin && SUPPORTED.contains(name)) {
                enabled.add(name);
                continue;
            }
            String reason = builtin ? "no such extension" : "python extensions are not supported";
            failed.add(name);
            warnings.add("*** failed to import extension \"" + name + "\": " + reason);
            if (required(config, name)) {
                throw new RepoFormatException(HgErrorKind.CONFIG, "failed to import extension \"" + name + "\": " + reason);
            }
        }
        return new State(Set.copyOf(enabled), List.copyOf(warnings), List.copyOf(failed));
    }

    /** A per-name value (plain or aliased) wins over the {@code *} value. */
    private static boolean required(ConfigSet config, String name) throws RepoFormatException {
        for (String key : new String[] {name + REQUIRED_SUFFIX, ALIAS_PREFIX + name + REQUIRED_SUFFIX}) {
            String v = config.get(SECTION, key);
            if (v != null) {
                return ConfigValues.parseBool(SECTION, key, v);
            }
        }
        String star = config.get(SECTION, "*" + REQUIRED_SUFFIX);
        return star != null && ConfigValues.parseBool(SECTION, "*" + REQUIRED_SUFFIX, star);
    }
}
