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
package io.github.search5.hg4j.internal.hooks;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.config.ConfigSet;
import io.github.search5.hg4j.internal.config.ConfigValues;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Extracts the hooks of one type from the {@code [hooks]} configuration section, in running order.
 *
 * <p>A name is {@code <type>} or {@code <type>.<suffix>}; an entry with a blank value does not exist. {@code priority.<name>}
 * and {@code <name>:run-with-plain} are not hooks.
 *
 * @implNote The order is higher priority first; for equal priority, by the position of the last definition (file read order,
 *     then order within the file).
 */
public final class HookDefinitions {
    private static final String SECTION = "hooks";
    private static final String PRIORITY = "priority.";
    private static final String PLAIN_SUFFIX = ":run-with-plain";

    private HookDefinitions() {}

    /**
     * Returns the hooks of {@code type}.
     *
     * @param config effective configuration
     * @param type hook type such as {@code pretxnchangegroup}
     * @return the hooks, by descending priority and then by definition order
     * @throws RepoFormatException if a {@code priority.*} value is not an integer or a {@code :run-with-plain} value is invalid
     */
    public static List<HookDefinition> forType(ConfigSet config, String type) throws RepoFormatException {
        List<HookDefinition> out = new ArrayList<>();
        for (String name : config.names(SECTION)) {
            if (name.startsWith(PRIORITY) || name.endsWith(PLAIN_SUFFIX) || !typeOf(name).equals(type)) {
                continue;
            }
            ConfigSet.Entry e = config.entry(SECTION, name);
            if (e == null || e.value().isBlank()) {
                continue;
            }
            out.add(new HookDefinition(name, type, e.value(), priority(config, name), e.order(), plain(config, name)));
        }
        out.sort(Comparator.comparingInt(HookDefinition::priority).reversed().thenComparingLong(HookDefinition::order));
        return out;
    }

    /**
     * Returns the type of a hook name.
     *
     * @param name {@code type} or {@code type.suffix}
     * @return the part before the first dot
     */
    public static String typeOf(String name) {
        int dot = name.indexOf('.');
        return dot < 0 ? name : name.substring(0, dot);
    }

    private static int priority(ConfigSet config, String name) throws RepoFormatException {
        String v = config.get(SECTION, PRIORITY + name);
        if (v == null) {
            return 0;
        }
        long n = ConfigValues.parseInt(SECTION, PRIORITY + name, v);
        return (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, n));
    }

    private static RunWithPlain plain(ConfigSet config, String name) throws RepoFormatException {
        String v = config.get(SECTION, name + PLAIN_SUFFIX);
        if (v == null) {
            return RunWithPlain.YES;
        }
        // As observed on Mercurial 7.2: the value is lower-case auto or a configuration boolean (1 yes true on always / 0 no false off never, any case).
        // AUTO is a configuration error, not a boolean; the error text is "... is not a boolean ('value')"
        if (v.strip().equals("auto")) {
            return RunWithPlain.AUTO;
        }
        return ConfigValues.parseBool(SECTION, name + PLAIN_SUFFIX, v.strip()) ? RunWithPlain.YES : RunWithPlain.NO;
    }
}
