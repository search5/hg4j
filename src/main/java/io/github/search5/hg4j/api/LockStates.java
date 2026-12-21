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
package io.github.search5.hg4j.api;

import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.internal.txn.RepoLock;
import io.github.search5.hg4j.internal.txn.TxnException;
import io.github.search5.hg4j.model.LockState;
import org.jspecify.annotations.Nullable;

/** Turns lock owner strings into the public {@link LockState}, for {@code HealthCommand} and for {@code LOCKED} exceptions. */
final class LockStates {
    private LockStates() {}

    /**
     * Parses an owner string {@code <host>:<pid>}: the host is everything before the last colon, the pid is the digits after it
     * (absent when they are not a number).
     */
    static LockState of(LockState.Kind kind, String owner) {
        int colon = owner.lastIndexOf(':');
        Long pid = null;
        try {
            pid = colon >= 0 ? Long.valueOf(owner.substring(colon + 1)) : null;
        } catch (NumberFormatException e) {
            pid = null;
        }
        return new LockState(kind, colon >= 0 ? owner.substring(0, colon) : owner, pid, RepoLock.isStale(owner));
    }

    /** The public exception of a failed lock wait: kind {@code LOCKED} with the owner when the wait recorded a readable one. */
    static HgRepositoryException locked(TxnException x) {
        String owner = x.owner();
        if (owner == null || owner.isEmpty()) {
            return new HgRepositoryException(String.valueOf(x.getMessage()), x.kind());
        }
        LockState.Kind kind = "wlock".equals(x.lockName()) ? LockState.Kind.WORKING_COPY : LockState.Kind.STORE;
        return new HgRepositoryException(String.valueOf(x.getMessage()), of(kind, owner));
    }

    /** Tells whether the exception is a lock timeout that carries an owner. */
    static boolean isLockedWithOwner(@Nullable TxnException x) {
        return x != null && x.kind() == io.github.search5.hg4j.errors.HgErrorKind.LOCKED && x.owner() != null;
    }
}
