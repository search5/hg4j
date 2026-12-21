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
package io.github.search5.hg4j;

import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.internal.config.EffectiveConfig;
import io.github.search5.hg4j.spi.CloneBundlePublisher;
import io.github.search5.hg4j.spi.HgEventListener;
import io.github.search5.hg4j.transport.AddressPolicy;
import org.jspecify.annotations.Nullable;
import java.nio.file.Path;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Immutable, thread-safe implementation of {@link HgEnvironment}.
 *
 * @implNote Defaults for {@link HgLimits} and {@link AddressPolicy} are obtained lazily, on first use, from
 *     their own default builders.
 */
final class HgEnvironmentImpl extends HgEnvironment implements EffectiveConfig.OverrideSource {
    /** Default callback executor (virtual threads). Stateless, so all environments share it. */
    private static final Executor DEFAULT_EXECUTOR = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("hg4j-callback-", 0).factory());

    private final Supplier<HgLimits> limits;
    private final Clock clock;
    private final boolean strictNodemap;
    private final HgHooks hooks;
    private final @Nullable Path hgExecutable;
    private final @Nullable CloneBundlePublisher publisher;
    private final @Nullable Predicate<String> exclusion;
    private final Supplier<AddressPolicy> addressPolicy;
    private final @Nullable HgEventListener listener;
    private final Executor executor;
    private final Map<String, Map<String, String>> overrides;
    private final Map<String, String> variables;

    private HgEnvironmentImpl(BuilderImpl b) {
        HgLimits setLimits = b.limits;
        AddressPolicy setPolicy = b.addressPolicy;
        this.limits = setLimits != null ? () -> setLimits : () -> HgLimits.builder().build();
        this.clock = b.clock;
        this.strictNodemap = b.strictNodemap;
        this.hooks = b.hooks;
        this.hgExecutable = b.hgExecutable;
        this.publisher = b.publisher;
        this.exclusion = b.exclusion;
        this.addressPolicy = setPolicy != null ? () -> setPolicy : AddressPolicy::defaults;
        this.listener = b.listener;
        this.executor = b.executor;
        // Keep insertion order (the run order of equal-priority hooks depends on it); Map.copyOf order varies per run.
        Map<String, Map<String, String>> copy = new LinkedHashMap<>();
        b.overrides.forEach((s, m) -> copy.put(s, Collections.unmodifiableMap(new LinkedHashMap<>(m))));
        this.overrides = Collections.unmodifiableMap(copy);
        this.variables = Map.copyOf(b.variables);
    }

    @Override
    public HgLimits limits() {
        return limits.get();
    }

    @Override
    public Clock clock() {
        return clock;
    }

    @Override
    public boolean strictNodemap() {
        return strictNodemap;
    }

    @Override
    public HgHooks hooks() {
        return hooks;
    }

    @Override
    public @Nullable Path hgExecutableForHooks() {
        return hgExecutable;
    }

    @Override
    public @Nullable CloneBundlePublisher cloneBundlePublisher() {
        return publisher;
    }

    @Override
    public @Nullable Predicate<String> bookmarkExclusion() {
        return exclusion;
    }

    @Override
    public AddressPolicy addressPolicy() {
        return addressPolicy.get();
    }

    @Override
    public @Nullable HgEventListener eventListener() {
        return listener;
    }

    @Override
    public Executor callbackExecutor() {
        return executor;
    }

    @Override
    public @Nullable String configOverride(String section, String name) {
        Map<String, String> m = overrides.get(section);
        return m == null ? null : m.get(name);
    }

    @Override
    public Map<String, String> environmentVariables() {
        return variables;
    }

    @Override
    public Map<String, Map<String, String>> configOverrides() {
        return overrides;
    }

    /** Builder implementation; {@code build()} copies the current values, so repeated builds are independent. */
    static final class BuilderImpl implements HgEnvironment.Builder {
        private @Nullable HgLimits limits;
        private Clock clock = Clock.systemDefaultZone();
        private boolean strictNodemap;
        private HgHooks hooks = HgHooks.builder().build();
        private @Nullable Path hgExecutable;
        private @Nullable CloneBundlePublisher publisher;
        private @Nullable Predicate<String> exclusion;
        private @Nullable AddressPolicy addressPolicy;
        private @Nullable HgEventListener listener;
        private Executor executor = DEFAULT_EXECUTOR;
        private final Map<String, Map<String, String>> overrides = new LinkedHashMap<>();
        private Map<String, String> variables = Map.copyOf(System.getenv());

        @Override
        public Builder configOverride(String section, String name, String value) {
            overrides.computeIfAbsent(Objects.requireNonNull(section), s -> new LinkedHashMap<>())
                    .put(Objects.requireNonNull(name), Objects.requireNonNull(value));
            return this;
        }

        @Override
        public Builder environmentVariables(Map<String, String> vars) {
            this.variables = Map.copyOf(vars);
            return this;
        }

        @Override
        public Builder limits(HgLimits l) {
            this.limits = Objects.requireNonNull(l);
            return this;
        }

        @Override
        public Builder strictNodemap(boolean strict) {
            this.strictNodemap = strict;
            return this;
        }

        @Override
        public Builder hooks(HgHooks h) {
            this.hooks = Objects.requireNonNull(h);
            return this;
        }

        @Override
        public Builder hgExecutableForHooks(@Nullable Path p) {
            this.hgExecutable = p;
            return this;
        }

        @Override
        public Builder cloneBundlePublisher(@Nullable CloneBundlePublisher p) {
            this.publisher = p;
            return this;
        }

        @Override
        public Builder bookmarkExclusion(@Nullable Predicate<String> e) {
            this.exclusion = e;
            return this;
        }

        @Override
        public Builder addressPolicy(AddressPolicy p) {
            this.addressPolicy = Objects.requireNonNull(p);
            return this;
        }

        @Override
        public Builder eventListener(@Nullable HgEventListener l) {
            this.listener = l;
            return this;
        }

        @Override
        public Builder callbackExecutor(Executor e) {
            this.executor = Objects.requireNonNull(e);
            return this;
        }

        @Override
        public Builder clock(Clock c) {
            this.clock = Objects.requireNonNull(c);
            return this;
        }

        @Override
        public HgEnvironment build() {
            return new HgEnvironmentImpl(this);
        }
    }
}
