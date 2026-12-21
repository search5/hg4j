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
package io.github.search5.hg4j.internal.serve;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.wire.WireOptions;
import io.github.search5.hg4j.server.LfsServing;
import java.io.IOException;
import java.nio.file.Path;
import java.util.function.Predicate;

/**
 * Opens the repository for each server request and derives the wire-handling options from the environment's limits.
 *
 * <p>The server objects do not use a caller-supplied {@code Hg} instance directly; every request opens its own repository
 * handle through this class.
 *
 * @implNote Stateless helper; all methods are static and safe to call from any thread.
 */
public final class WireSetup {
    private WireSetup() {}

    /**
     * Opens the repository at {@code root} for one request.
     *
     * @param root repository root directory
     * @param env environment supplying limits, listeners, and configuration
     * @return a freshly opened repository handle
     * @throws IOException if the repository cannot be opened (including a malformed repository format)
     */
    public static OpenRepo open(Path root, HgEnvironment env) throws IOException {
        return OpenRepo.open(root, env);
    }

    /**
     * Opens the repository like {@link #open(Path, HgEnvironment)} and sets the display name used in events.
     *
     * @param root repository root directory
     * @param env environment supplying limits, listeners, and configuration
     * @param displayName repository name reported in events (the name of the {@code Hg} created by the server object);
     *     may be {@code null}
     * @return a freshly opened repository handle
     * @throws IOException if the repository cannot be opened (including a malformed repository format)
     * @implNote A write listener is installed that schedules the clone-bundle check, because pushes and pushkey requests
     *     received by the server are writes too.
     */
    public static OpenRepo open(Path root, HgEnvironment env, @org.jspecify.annotations.Nullable String displayName) throws IOException {
        OpenRepo repo = OpenRepo.open(root, env);
        repo.setDisplayName(displayName);
        repo.setWriteListener(io.github.search5.hg4j.internal.clonebundle.CloneBundleCheck::schedule);
        return repo;
    }

    /**
     * Builds the options used for receiving pushes and for read commands, with LFS handling following the configuration.
     *
     * @param repo open repository
     * @param readOnlyForBatch whether write commands inside a batch must be refused
     * @return the wire options
     * @throws IOException if reading the configured limits fails
     * @implNote The read-only decision belongs to the transport layer, so callers normally pass {@code false}.
     */
    public static WireOptions options(OpenRepo repo, boolean readOnlyForBatch) throws IOException {
        return options(repo, readOnlyForBatch, LfsServing.FOLLOW_CONFIG);
    }

    /**
     * Builds the wire options with an explicit LFS mode.
     *
     * @param repo open repository
     * @param readOnlyForBatch whether write commands inside a batch must be refused
     * @param lfs whether LFS handling follows the configuration or is forced on or off by the application
     * @return the wire options
     * @throws IOException if reading the configured limits fails
     * @implNote A push body limit of {@code null} in {@link HgLimits} becomes {@code 0} (no limit). The lock timeout is taken
     *     from the limits and is read only by requests that take the repository lock, so an invalid value fails only those
     *     requests. A skipped line in a pull-bundle manifest is reported as a {@code WARNING} event only when an event
     *     listener is installed; the event does not contain any server-side path.
     */
    public static WireOptions options(OpenRepo repo, boolean readOnlyForBatch, LfsServing lfs) throws IOException {
        return options(repo, readOnlyForBatch, lfs, null);
    }

    /**
     * Builds the options and applies the application's server policy (evolution exchange and the callbacks).
     *
     * @param repo the opened repository
     * @param readOnlyForBatch whether write commands inside a batch must be refused
     * @param lfs the application's LFS switch
     * @param policy the server policy, or {@code null} for the defaults
     * @return the options
     * @throws IOException if the repository settings cannot be read
     */
    public static WireOptions options(OpenRepo repo, boolean readOnlyForBatch, LfsServing lfs,
            io.github.search5.hg4j.server.@org.jspecify.annotations.Nullable HgServerPolicy policy) throws IOException {
        HgEnvironment env = repo.environment();
        HgLimits limits = env.limits();
        WireOptions o = new WireOptions();
        Predicate<String> excl = env.bookmarkExclusion();
        if (excl != null) {
            o.push.bookmarkExcluded = excl;
        }
        Long max = limits.pushBodyMaxBytes();
        o.push.maxBodyBytes = max == null ? 0 : max;
        o.push.lockTimeout = limits.lockTimeout();
        o.push.readOnly = readOnlyForBatch;
        o.push.lfs = lfs;
        if (policy != null) {
            o.push.evolutionExchange = policy.evolutionExchange();
            o.push.obsMarkerPolicy = policy.obsMarkerPolicy();
            o.push.topicSupport = policy.topicSupport();
            o.push.rejectPublishCreatingHeads = policy.rejectPublishCreatingHeads();
            o.push.publishPolicy = policy.publishPolicy();
        }
        if (env.eventListener() != null) {
            o.skippedLine = (line, reason) -> repo.notifyEvent(io.github.search5.hg4j.spi.HgEvent.Kind.WARNING, null,
                    "pull bundle manifest line " + line + " skipped: " + reason,
                    java.util.Map.of("source", "pullbundles", "line", Integer.toString(line), "reason", reason));
        }
        return o;
    }
}
