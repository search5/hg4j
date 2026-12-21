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

import io.github.search5.hg4j.HgConfig;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import org.jspecify.annotations.Nullable;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Read-only view of the effective configuration, the implementation of {@link HgConfig}.
 *
 * <p>Overrides supplied by the environment win over every file, so a repository's {@code .hg/hgrc} cannot change a value that
 * the application set in code. A value that cannot be interpreted raises {@code HgRepositoryException} with kind {@code CONFIG}.
 *
 * @apiNote This is a trust boundary: application overrides are never shadowed by repository files. The view is immutable
 *     after construction and may be shared between threads.
 */
public final class EffectiveConfig implements HgConfig {
    private final ConfigSet files;
    private final Map<String, Map<String, String>> overrides; // section -> (name -> value)

    private final List<String> untrustedFiles;

    /**
     * Creates a view with no ignored files.
     *
     * @param files the settings read from files
     * @param overrides the overrides, {@code section -> (name -> value)}, which win over {@code files}
     */
    public EffectiveConfig(ConfigSet files, Map<String, Map<String, String>> overrides) {
        this(files, overrides, List.of());
    }

    private EffectiveConfig(ConfigSet files, Map<String, Map<String, String>> overrides, List<String> untrustedFiles) {
        this.files = files;
        this.overrides = overrides;
        this.untrustedFiles = untrustedFiles;
    }

    /**
     * Returns the names (without directories) of the repository configuration files that were ignored as a whole because their owner is not trusted.
     *
     * @return the names; empty when {@code ui.report_untrusted} is false
     */
    public List<String> untrustedFiles() {
        return untrustedFiles;
    }

    /**
     * Returns the file settings with the overrides applied, as a new set. The hook definitions are read from it.
     *
     * @return a new {@link ConfigSet}
     */
    public ConfigSet toConfigSet() {
        ConfigSet merged = new ConfigSet();
        for (String section : files.sections()) {
            for (String name : files.names(section)) {
                String v = files.get(section, name);
                if (v != null) {
                    merged.set(section, name, v);
                }
            }
        }
        overrides.forEach((section, m) -> m.forEach((name, v) -> merged.set(section, name, v)));
        files.untrustedHooks().forEach(merged::addUntrustedHook);
        return merged;
    }

    /**
     * Loads the configuration from the environment and a repository directory.
     *
     * @param environment the environment; if it is an {@link OverrideSource} its overrides are applied
     * @param repoRoot the repository root, or {@code null} for no repository
     * @return the effective configuration
     * @throws RepoFormatException with kind {@code CONFIG} on a syntax error in a configuration file
     */
    public static EffectiveConfig open(HgEnvironment environment, @Nullable Path repoRoot) throws RepoFormatException {
        Map<String, Map<String, String>> overrides = environment instanceof OverrideSource src ? src.configOverrides() : Map.of();
        ConfigLoader.Result r = ConfigLoader.load(environment.environmentVariables(), repoRoot, overrides);
        return new EffectiveConfig(r.config(), overrides, List.copyOf(r.untrustedFiles()));
    }

    /** An environment that can list all its override values. */
    public interface OverrideSource {
        /**
         * Returns the overrides.
         *
         * @return {@code section -> (name -> value)}
         */
        Map<String, Map<String, String>> configOverrides();
    }

    @Override
    public @Nullable String get(String section, String name) {
        Map<String, String> m = overrides.get(section);
        String o = m == null ? null : m.get(name);
        return o != null ? o : files.get(section, name);
    }

    @Override
    public boolean getBoolean(String section, String name, boolean defaultValue) throws HgRepositoryException {
        String v = get(section, name);
        try {
            return v == null ? defaultValue : ConfigValues.parseBool(section, name, v);
        } catch (RepoFormatException e) {
            throw wrap(e);
        }
    }

    @Override
    public long getLong(String section, String name, long defaultValue) throws HgRepositoryException {
        String v = get(section, name);
        try {
            return v == null ? defaultValue : ConfigValues.parseInt(section, name, v);
        } catch (RepoFormatException e) {
            throw wrap(e);
        }
    }

    @Override
    public long getByteSize(String section, String name, long defaultValue) throws HgRepositoryException {
        String v = get(section, name);
        try {
            return v == null ? defaultValue : ConfigValues.parseByteSize(section, name, v);
        } catch (RepoFormatException e) {
            throw wrap(e);
        }
    }

    @Override
    public List<String> getList(String section, String name) {
        String v = get(section, name);
        return v == null ? List.of() : ConfigValues.parseList(v);
    }

    @Override
    public Set<String> sections() {
        Set<String> out = new LinkedHashSet<>(files.sections());
        out.addAll(overrides.keySet());
        return out;
    }

    private static HgRepositoryException wrap(RepoFormatException e) {
        return new HgRepositoryException(e.getMessage(), e.kind(), e);
    }
}
