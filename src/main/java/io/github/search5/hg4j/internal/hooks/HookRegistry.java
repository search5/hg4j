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

import io.github.search5.hg4j.hooks.HgHook;
import io.github.search5.hg4j.hooks.HgPostHook;
import io.github.search5.hg4j.hooks.HookContext;
import io.github.search5.hg4j.hooks.HookPoint;
import org.jspecify.annotations.Nullable;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Immutable collection of the Java hooks an application registered (the content of the public {@code HgHooks}).
 *
 * <p>A named hook is linked to a {@code java:name} entry in the configuration; unnamed hooks are collected per hook point in
 * registration order. Pre hooks and post hooks have separate name spaces.
 */
public final class HookRegistry {
    /** Shape of the name after {@code java:}. */
    public static final Pattern NAME = Pattern.compile("[A-Za-z0-9_.-]+");
    private static final HookRegistry EMPTY = new HookRegistry(Map.of(), Map.of(), new EnumMap<>(HookPoint.class),
            new EnumMap<>(HookPoint.class));

    private final Map<String, HgHook<? super HookContext>> named;
    private final Map<String, HgPostHook<? super HookContext>> namedPost;
    private final Map<HookPoint, List<HgHook<? extends HookContext>>> pre;
    private final Map<HookPoint, List<HgPostHook<? extends HookContext>>> post;

    private HookRegistry(Map<String, HgHook<? super HookContext>> named, Map<String, HgPostHook<? super HookContext>> namedPost,
            Map<HookPoint, List<HgHook<? extends HookContext>>> pre, Map<HookPoint, List<HgPostHook<? extends HookContext>>> post) {
        this.named = named;
        this.namedPost = namedPost;
        this.pre = pre;
        this.post = post;
    }

    /**
     * Returns the registry without any hook.
     *
     * @return the empty registry
     */
    public static HookRegistry empty() {
        return EMPTY;
    }

    /**
     * Returns a named pre hook.
     *
     * @param name the name after {@code java:}
     * @return the hook, or {@code null} if none is registered
     */
    public @Nullable HgHook<? super HookContext> findNamed(String name) {
        return named.get(name);
    }

    /**
     * Returns a named post hook.
     *
     * @param name the name after {@code java:}
     * @return the hook, or {@code null} if none is registered
     */
    public @Nullable HgPostHook<? super HookContext> findNamedPost(String name) {
        return namedPost.get(name);
    }

    /**
     * Returns the unnamed pre hooks of a hook point.
     *
     * @param point the hook point
     * @return the hooks in registration order
     */
    public List<HgHook<? extends HookContext>> unnamedFor(HookPoint point) {
        return pre.getOrDefault(point, List.of());
    }

    /**
     * Returns the unnamed post hooks of a hook point.
     *
     * @param point the hook point
     * @return the hooks in registration order
     */
    public List<HgPostHook<? extends HookContext>> unnamedPostFor(HookPoint point) {
        return post.getOrDefault(point, List.of());
    }

    /** Mutable builder; {@link #build()} returns a snapshot of its current state. */
    public static final class Builder {
        private final Map<String, HgHook<? super HookContext>> named = new HashMap<>();
        private final Map<String, HgPostHook<? super HookContext>> namedPost = new HashMap<>();
        private final Map<HookPoint, List<HgHook<? extends HookContext>>> pre = new EnumMap<>(HookPoint.class);
        private final Map<HookPoint, List<HgPostHook<? extends HookContext>>> post = new EnumMap<>(HookPoint.class);

        /**
         * Registers a named pre hook.
         *
         * @param name hook name; stripped, and must match {@link HookRegistry#NAME}
         * @param hook the hook
         * @return this builder
         * @throws IllegalArgumentException if the name is invalid or already registered
         */
        public Builder named(String name, HgHook<? super HookContext> hook) {
            put(named, name, hook);
            return this;
        }

        /**
         * Registers a named post hook; same rules as {@link #named}.
         *
         * @param name hook name
         * @param hook the hook
         * @return this builder
         */
        public Builder namedPost(String name, HgPostHook<? super HookContext> hook) {
            put(namedPost, name, hook);
            return this;
        }

        /**
         * Appends an unnamed pre hook for a hook point.
         *
         * @param point the hook point
         * @param hook the hook
         * @return this builder
         */
        public Builder pre(HookPoint point, HgHook<? extends HookContext> hook) {
            pre.computeIfAbsent(point, p -> new ArrayList<>()).add(java.util.Objects.requireNonNull(hook));
            return this;
        }

        /**
         * Appends an unnamed post hook for a hook point.
         *
         * @param point the hook point
         * @param hook the hook
         * @return this builder
         */
        public Builder post(HookPoint point, HgPostHook<? extends HookContext> hook) {
            post.computeIfAbsent(point, p -> new ArrayList<>()).add(java.util.Objects.requireNonNull(hook));
            return this;
        }

        private static <T> void put(Map<String, T> map, String name, T hook) {
            String n = name.strip();
            if (!NAME.matcher(n).matches()) {
                throw new IllegalArgumentException("hook name must match [A-Za-z0-9_.-]+: '" + name + "'");
            }
            if (map.putIfAbsent(n, java.util.Objects.requireNonNull(hook)) != null) {
                throw new IllegalArgumentException("hook name already registered: " + n);
            }
        }

        /**
         * Returns an immutable registry with a copy of the current state.
         *
         * @return the registry
         */
        public HookRegistry build() {
            Map<HookPoint, List<HgHook<? extends HookContext>>> p = new EnumMap<>(HookPoint.class);
            pre.forEach((k, v) -> p.put(k, List.copyOf(v)));
            Map<HookPoint, List<HgPostHook<? extends HookContext>>> q = new EnumMap<>(HookPoint.class);
            post.forEach((k, v) -> q.put(k, List.copyOf(v)));
            return new HookRegistry(Map.copyOf(named), Map.copyOf(namedPost), p, q);
        }
    }
}
