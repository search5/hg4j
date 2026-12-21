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
package io.github.search5.hg4j.server;

/**
 * Decides, once per request, whether the new obsolescence markers of the request may be stored.
 *
 * <p>A user who may push may add a marker that hides another user's draft changeset, and the library does not check who wrote
 * a marker. Use this callback to refuse such requests. <b>Warning:</b> if a server allows anonymous push and evolution exchange
 * is on, an anonymous user can hide every draft; refuse the request here or switch anonymous push off.
 *
 * @apiNote Implementations must be thread safe: the server calls them on the thread of each request. The default policy
 *     allows everything.
 */
@FunctionalInterface
public interface ObsMarkerPolicy {
    /**
     * Judges the markers of one request.
     *
     * <p>Called after all parts of the request are read and before the transaction closes, so changesets of the same request
     * are visible in {@code context}. A refusal cancels the whole request.
     *
     * @param newMarkers the markers that were not stored before, each once; read it once from the start, it is not a list
     *     (a request can carry a million markers). A marker with 32-byte nodes cannot be shown as a {@code NodeId} and is left out
     *     of the iteration, though {@code newCount} counts it
     * @param newCount the number of new markers
     * @param context the request
     * @return the decision
     */
    Decision check(Iterable<ObsMarker> newMarkers, long newCount, RequestContext context);

    /**
     * Returns the policy that allows every request.
     *
     * @return the allowing policy
     */
    static ObsMarkerPolicy allowAll() {
        return (markers, count, ctx) -> Decision.allow();
    }
}
