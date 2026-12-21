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

import org.jspecify.annotations.Nullable;

/**
 * State of one repository lock. {@code HealthCommand} reports it without changing anything.
 *
 * @apiNote A person can read this value and instruct a release with {@code BreakLockCommand.setExpected(lockState)};
 *     the lock is broken only if it still equals the value that was seen.
 * @param kind which lock
 * @param ownerHost owner host, as written in the lock file
 * @param ownerPid owner process id, or {@code null} if it cannot be read
 * @param stale whether the lock is stale (the owner host is this host and the process no longer exists)
 */
public record LockState(Kind kind, String ownerHost, @Nullable Long ownerPid, boolean stale) {

    /** Kind of lock. */
    public enum Kind {
        /** The repository (store) lock. */
        STORE,
        /** The working copy lock ({@code wlock}). */
        WORKING_COPY
    }
}
