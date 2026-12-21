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
 * A format that a clone bundle check did not create, and why. Immutable.
 *
 * @param format the format name, for example {@code gzip-v2}
 * @param reason the reason
 */
public record CloneBundleSkip(String format, Reason reason) {

    /** Reason a format was not created. */
    public enum Reason {
        /** The criteria (ratio, revision count) were not reached, so nothing needs to be created. */
        UP_TO_DATE,
        /** There is no visible changeset (an empty repository); this is not an error. */
        EMPTY_REPOSITORY,
        /** The publish callback failed, so it was not added to the list; the next check tries again. */
        PUBLISH_FAILED,
        /** A check of the same repository is already running, so this one was skipped. */
        ALREADY_RUNNING
    }
}
