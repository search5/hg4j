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

import org.jspecify.annotations.Nullable;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The collection of loaded settings, a map {@code (section, name) -> text}.
 *
 * <p>A value read later overrides an earlier one. Section and name are case sensitive. Every assignment receives a fresh
 * sequence number, so the order of the "last defined position" can be recovered, which fixes the order of hooks.
 *
 * @apiNote Not thread safe: one thread builds the set while files are read and nobody changes it afterwards.
 */
public final class ConfigSet {
    /**
     * A value and the sequence number of its last assignment.
     *
     * @param value the setting text
     * @param order the sequence number; larger means defined later
     */
    public record Entry(String value, long order) {}

    private final Map<String, Map<String, Entry>> data = new HashMap<>();
    private long counter;
    /** Names under {@code [hooks]} that are defined only in untrusted repository configuration files; their values are neither read nor stored. */
    private final Set<String> untrustedHooks = new LinkedHashSet<>();

    /** Creates an empty set. */
    public ConfigSet() {}

    /**
     * Assigns a value. An existing value is overridden and moves to the end of the order.
     *
     * @param section the section name
     * @param name the setting name
     * @param value the text
     */
    public void set(String section, String name, String value) {
        data.computeIfAbsent(section, s -> new HashMap<>()).put(name, new Entry(value, ++counter));
    }

    /** Replaces the value with one extended by a continuation line; the position in the order is kept. */
    void extend(String section, String name, String value) {
        Map<String, Entry> m = data.get(section);
        Entry e = m == null ? null : m.get(name);
        if (e != null) {
            m.put(name, new Entry(value, e.order()));
        }
    }

    /**
     * Implements {@code %unset}: removes the setting, including definitions from every file read so far. Does nothing when absent.
     *
     * @param section the section name
     * @param name the setting name
     */
    public void unset(String section, String name) {
        Map<String, Entry> m = data.get(section);
        if (m != null) {
            m.remove(name);
            if (m.isEmpty()) {
                data.remove(section);
            }
        }
    }

    /**
     * Returns the text of a setting.
     *
     * @param section the section name
     * @param name the setting name
     * @return the value, or {@code null} when it is not set
     */
    public @Nullable String get(String section, String name) {
        Entry e = entry(section, name);
        return e == null ? null : e.value();
    }

    /**
     * Returns a setting with its sequence number.
     *
     * @param section the section name
     * @param name the setting name
     * @return the entry, or {@code null} when it is not set
     */
    public @Nullable Entry entry(String section, String name) {
        Map<String, Entry> m = data.get(section);
        return m == null ? null : m.get(name);
    }

    /**
     * Returns every setting as {@code section.name -> value}.
     *
     * @return a new map ordered by the sequence of the last assignment
     */
    public Map<String, String> asMap() {
        List<Map.Entry<String, Entry>> all = new ArrayList<>();
        data.forEach((sec, m) -> m.forEach((n, e) -> all.add(Map.entry(sec + "." + n, e))));
        all.sort(Comparator.comparingLong(x -> x.getValue().order()));
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, Entry> x : all) {
            out.put(x.getKey(), x.getValue().value());
        }
        return out;
    }

    /**
     * Returns the names of the sections that hold at least one value.
     *
     * @return a new set
     */
    public Set<String> sections() {
        return new LinkedHashSet<>(data.keySet());
    }

    /**
     * Returns the setting names of a section.
     *
     * @param section the section name
     * @return the names ordered by the sequence of the last assignment; empty when the section is absent
     */
    public List<String> names(String section) {
        Map<String, Entry> m = data.get(section);
        if (m == null) {
            return List.of();
        }
        List<Map.Entry<String, Entry>> all = new ArrayList<>(m.entrySet());
        all.sort(Comparator.comparingLong(x -> x.getValue().order()));
        List<String> out = new ArrayList<>(all.size());
        for (Map.Entry<String, Entry> x : all) {
            out.add(x.getKey());
        }
        return out;
    }

    /**
     * Remembers a {@code [hooks]} name from an ignored untrusted file, so that the hook runner can report a hook that was not run.
     *
     * @param name the hook name
     */
    public void addUntrustedHook(String name) {
        untrustedHooks.add(name);
    }

    /**
     * Returns the hook names defined only in ignored untrusted files.
     *
     * @return an unmodifiable view in definition order
     */
    public Set<String> untrustedHooks() {
        return java.util.Collections.unmodifiableSet(untrustedHooks);
    }
}
