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

import org.jspecify.annotations.Nullable;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.spi.CloneBundlePublisher;
import io.github.search5.hg4j.spi.HgEventListener;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.function.Predicate;

/**
 * Application-wide environment: one place for the clock, limits, hooks, address policy, callbacks and
 * configuration overrides that a library like JGit spreads over {@code FS}, {@code SystemReader} and a global
 * {@code Config}.
 *
 * <p>Create it once at application start and pass it to every {@code Hg.open}. An application may create
 * several environments (tests give different clocks and limits). There is no facility to run external
 * programs; the only exception is the {@code HG} variable path handed to shell hooks.
 *
 * @apiNote Shared, immutable and thread safe. Only the shared state inside (request permit counters, the
 *     callback executor) is synchronized internally.
 * @apiNote Everything here is set by the application in code. A repository's {@code .hg/hgrc} cannot change
 *     these values (trust boundary). Configuration overrides win over every configuration file, and
 *     environment variables are given as a map because the JVM cannot change its own environment.
 * @apiNote Strict nodemap mode is a code setting, not an {@code .hg/hgrc} key.
 */
public abstract class HgEnvironment {

    HgEnvironment() {}

    /**
     * Returns a builder initialised with defaults.
     *
     * @return a new builder
     */
    public static Builder builder() {
        return new HgEnvironmentImpl.BuilderImpl();
    }

    /**
     * Returns the limits and time settings.
     *
     * @return the limits; the default object if none were set, never {@code null}
     */
    public abstract HgLimits limits();

    /**
     * Returns the clock used for timestamps.
     *
     * <p>The time and offset of a new changeset created without an explicit date come from
     * {@code clock.instant()} and the zone rules of {@code clock.getZone()} (including daylight saving).
     * The clock also decides signature validity times.
     *
     * @apiNote The default is {@code Clock.systemDefaultZone()}, which uses the JVM default time zone. Tests
     *     can supply {@code Clock.fixed}.
     * @return the clock
     */
    public abstract Clock clock();

    /**
     * Returns whether strict nodemap mode is on.
     *
     * @apiNote The default is {@code false}. When on, a read that meets a corrupt nodemap fails with
     *     {@code HgRepositoryException} of kind {@code CORRUPT}.
     * @return the setting
     */
    public abstract boolean strictNodemap();

    /**
     * Returns the hooks registered by the application (named {@code java:} hooks and unnamed hooks).
     *
     * @return the hooks; an empty {@code HgHooks} if none were registered
     */
    public abstract HgHooks hooks();

    /**
     * Returns the path given to shell hooks in the {@code HG} variable.
     *
     * @apiNote If {@code null}, the {@code hg} found on {@code PATH} is used, and if there is none the
     *     variable is not set.
     * @return the path, or {@code null}
     */
    public abstract @Nullable Path hgExecutableForHooks();

    /**
     * Returns the callback that publishes clone bundles.
     *
     * @apiNote If {@code null}, clone bundles are only served inline.
     * @return the publisher, or {@code null}
     */
    public abstract @Nullable CloneBundlePublisher cloneBundlePublisher();

    /**
     * Returns the predicate that excludes bookmarks from exchange.
     *
     * @return the predicate, or {@code null} for no exclusion
     */
    public abstract @Nullable Predicate<String> bookmarkExclusion();

    /**
     * Returns the policy that decides which remote addresses may be contacted.
     *
     * @apiNote If none was set, only the default rejected ranges apply.
     * @return the policy, never {@code null}
     */
    public abstract AddressPolicy addressPolicy();

    /**
     * Returns the listener for events (warnings, write completion).
     *
     * @apiNote If {@code null}, warnings go only to {@code System.Logger}.
     * @return the listener, or {@code null}
     */
    public abstract @Nullable HgEventListener eventListener();

    /**
     * Returns the executor for callbacks, used to run the on-change check for clone bundles separately from
     * writes.
     *
     * @apiNote The default is a virtual-thread executor. The publish callback runs on the checking thread:
     *     a thread of this executor for an on-change check, or the calling thread when the application asks
     *     for an immediate check.
     * @return the executor
     */
    public abstract Executor callbackExecutor();

    /**
     * Returns an override for a configuration value.
     *
     * @param section section name
     * @param name key within the section
     * @return the override, or {@code null} if none; an override beats every configuration file
     */
    public abstract @Nullable String configOverride(String section, String name);

    /**
     * Returns the environment variables visible to configuration reading.
     *
     * @apiNote The default is the process environment.
     * @return an immutable copy of the map
     */
    public abstract Map<String, String> environmentVariables();

    /**
     * Builder for {@link HgEnvironment}.
     *
     * @apiNote The same builder may be built several times; each result is independent.
     */
    public interface Builder {
        /**
         * Sets one value that beats every configuration file.
         *
         * @param section section name
         * @param name key within the section
         * @param value the value, for example {@code ("lfs", "url", "null://")}
         * @return this builder
         */
        Builder configOverride(String section, String name, String value);

        /**
         * Supplies environment variables such as {@code HGRCPATH} as a map.
         *
         * @apiNote Replaces the process environment instead of adding to it.
         * @param variables the variables
         * @return this builder
         */
        Builder environmentVariables(Map<String, String> variables);

        /**
         * Sets the limits.
         *
         * @param limits the limits
         * @return this builder
         */
        Builder limits(HgLimits limits);

        /**
         * Turns strict nodemap mode on or off.
         *
         * @param strict {@code true} to fail on a corrupt nodemap
         * @return this builder
         */
        Builder strictNodemap(boolean strict);

        /**
         * Sets the application hooks.
         *
         * @param hooks the hooks
         * @return this builder
         */
        Builder hooks(HgHooks hooks);

        /**
         * Sets the path passed to shell hooks in the {@code HG} variable.
         *
         * @param hgExecutable the path, or {@code null} to use {@code PATH}
         * @return this builder
         */
        Builder hgExecutableForHooks(@Nullable Path hgExecutable);

        /**
         * Sets the clone bundle publish callback.
         *
         * @param publisher the publisher, or {@code null} for inline serving only
         * @return this builder
         */
        Builder cloneBundlePublisher(@Nullable CloneBundlePublisher publisher);

        /**
         * Sets the predicate that excludes bookmarks from exchange.
         *
         * @apiNote The predicate must answer the same for the same name within one request. If it throws, the
         *     request fails and nothing is written. It may be called twice for a diverged name {@code X@n}
         *     and its base {@code X}.
         * @param exclusion the predicate, or {@code null} for no exclusion
         * @return this builder
         */
        Builder bookmarkExclusion(@Nullable Predicate<String> exclusion);

        /**
         * Sets the remote address policy.
         *
         * @param policy the policy
         * @return this builder
         */
        Builder addressPolicy(AddressPolicy policy);

        /**
         * Sets the event listener.
         *
         * @param listener the listener, or {@code null} for logging only
         * @return this builder
         */
        Builder eventListener(@Nullable HgEventListener listener);

        /**
         * Sets the callback executor.
         *
         * @param executor the executor
         * @return this builder
         */
        Builder callbackExecutor(Executor executor);

        /**
         * Sets the clock.
         *
         * @param clock the clock
         * @return this builder
         */
        Builder clock(Clock clock);

        /**
         * Creates the environment.
         *
         * @return a new environment
         */
        HgEnvironment build();
    }
}
