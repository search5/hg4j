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
package io.github.search5.hg4j.model;

/**
 * What the obsolescence markers received by one {@code pull} or {@code unbundle} changed. Immutable.
 *
 * @param newMarkers number of markers that were not in the repository before (duplicates are not counted); 0 when the evolution
 *     exchange is off or no marker arrived
 * @param obsoletedChangesets number of changesets that became obsolete through them, counted once per changeset; public
 *     changesets, changesets the markers name but the repository does not have, changesets that were obsolete before, and
 *     secret changesets (which the repository does not show in its served range) are not counted
 */
public record ObsMarkerEffects(long newMarkers, long obsoletedChangesets) {
    /** No marker received. */
    public static final ObsMarkerEffects NONE = new ObsMarkerEffects(0, 0);
}
