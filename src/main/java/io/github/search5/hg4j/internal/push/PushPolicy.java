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
package io.github.search5.hg4j.internal.push;

import io.github.search5.hg4j.server.LfsServing;
import java.util.function.Predicate;

/**
 * Decisions that the application makes for push reception, and limits.
 *
 * @apiNote The defaults are: not read-only, no excluded bookmark, lock wait from the repository settings, no body limit, and LFS
 *     following the repository configuration. The fields are plain and not synchronized; set them before the policy is shared.
 */
public final class PushPolicy {
    /** Whether {@code obsmarkers} parts are received and markers are exchanged; off by default. */
    public boolean evolutionExchange;
    /** The application's decision on the new markers of a request; {@code null} allows everything. */
    public io.github.search5.hg4j.server.@org.jspecify.annotations.Nullable ObsMarkerPolicy obsMarkerPolicy;
    /** Whether the topic list commands are offered; off by default. */
    public boolean topicSupport;
    /** Whether a push that makes drafts public is refused when it raises the number of heads without a topic; off by default. */
    public boolean rejectPublishCreatingHeads;
    /** The application's decision on a request that publishes changesets; {@code null} allows everything. */
    public io.github.search5.hg4j.server.@org.jspecify.annotations.Nullable PublishPolicy publishPolicy;
    /** Refuses every request that would change the repository, before anything is applied. */
    public boolean readOnly;
    /** Tells which bookmark names are excluded from the exchange. */
    public Predicate<String> bookmarkExcluded = n -> false;
    /** Lock wait in milliseconds. At 0 or less the repository setting {@code ui.timeout} and {@link #lockTimeout} apply. */
    public long lockWaitMillis;
    /** The application's lock wait limit ({@code HgLimits.lockTimeout}), or {@code null} for none. */
    public java.time.@org.jspecify.annotations.Nullable Duration lockTimeout;
    /** Limit on the request body in bytes; 0 or less means none. When exceeded the rest of the body is not read and the request is refused. */
    public long maxBodyBytes;
    /** The application's LFS switch: when off, objects of new LFS revisions are not checked; when on, they are checked even if the configuration says false. */
    public LfsServing lfs = LfsServing.FOLLOW_CONFIG;
}
