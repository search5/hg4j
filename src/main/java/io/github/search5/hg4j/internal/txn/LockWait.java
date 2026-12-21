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
package io.github.search5.hg4j.internal.txn;

import io.github.search5.hg4j.internal.config.ServerSettings;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.spi.HgEvent;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;

/**
 * Bundles how to wait for a lock into one value: the longest wait, the notice after the {@code ui.timeout.warn} setting
 * (seconds; a negative value disables the notice), and the cancellation and deadline check polled while waiting. Every place that
 * acquires a lock goes through this class.
 *
 * <p>Notice: when the lock is not obtained within the warn time, one warning event is emitted; if the lock is obtained after a
 * notice, a second event {@code got lock after N seconds} follows. Text and attributes never carry a path, host, process number
 * or owner string, only the lock kind ({@code lock.kind}) and the seconds. Without a repository there is no notice.
 *
 * <p>Cancellation: when the check turns true, the wait stops and ends with {@code CANCELLED}.
 *
 * @apiNote When the command deadline is what expired, the public layer turns the {@code CANCELLED} outcome (and a {@code LOCKED}
 *     timeout) into {@code TIMEOUT}; if only the lock wait limit passed, {@code LOCKED} is kept.
 * @implNote The setting is read once in the factory; if it cannot be read, notices are disabled instead of failing.
 */
public final class LockWait {
    private final @Nullable OpenRepo repo;
    private final long waitMillis;
    private final long warnMillis;
    private final @Nullable BooleanSupplier cancelled;

    private LockWait(@Nullable OpenRepo repo, long waitMillis, long warnMillis, @Nullable BooleanSupplier cancelled) {
        this.repo = repo;
        this.waitMillis = waitMillis;
        this.warnMillis = warnMillis;
        this.cancelled = cancelled;
    }

    /** Creates the wait from a hook set: the repository comes from the hook runner, the cancellation check from the set. */
    static LockWait of(TxnHooks hooks, long waitMillis) {
        return of(hooks.runner().repository(), waitMillis, hooks.cancelled());
    }

    /**
     * Creates a wait.
     *
     * @param repo the repository that supplies the {@code ui.timeout.warn} setting and receives notices; {@code null} for no
     *     notice
     * @param waitMillis the longest wait in milliseconds; negative waits without limit, zero does not wait
     * @param cancelled the cancellation and deadline check, or {@code null} for none
     * @return the wait; the setting is read here, once
     */
    public static LockWait of(@Nullable OpenRepo repo, long waitMillis, @Nullable BooleanSupplier cancelled) {
        if (repo == null) {
            return new LockWait(null, waitMillis, -1, cancelled);
        }
        try {
            long s = new ServerSettings(repo.config().toConfigSet()).uiTimeoutWarn();
            return new LockWait(repo, waitMillis, s < 0 ? -1 : s * 1000, cancelled);
        } catch (java.io.IOException | RuntimeException e) {
            return new LockWait(null, waitMillis, -1, cancelled);
        }
    }

    /**
     * Creates a wait with only a time limit, without notices or cancellation.
     *
     * @param waitMillis the longest wait in milliseconds; negative waits without limit
     * @return the wait
     */
    public static LockWait plain(long waitMillis) {
        return new LockWait(null, waitMillis, -1, null);
    }

    /**
     * Returns the longest wait in milliseconds; negative means without limit.
     *
     * @return the longest wait in milliseconds
     */
    public long waitMillis() {
        return waitMillis;
    }

    /** Tells whether cancellation or the deadline has been requested. */
    boolean isCancelled() {
        BooleanSupplier c = cancelled;
        return c != null && c.getAsBoolean();
    }

    /**
     * Acquires one lock file.
     *
     * @param lockFile the lock file
     * @param kind {@code wlock} or {@code lock}; it becomes the notice attribute {@code lock.kind}
     * @return the held lock
     * @throws TxnException of kind {@code LOCKED} on timeout, {@code CANCELLED} on cancellation or interrupt, {@code IO} on errors
     */
    public RepoLock acquire(Path lockFile, String kind) throws TxnException {
        OpenRepo r = repo;
        if (r == null || warnMillis < 0) {
            return RepoLock.acquire(lockFile, waitMillis, -1, null, cancelled);
        }
        return RepoLock.acquire(lockFile, waitMillis, warnMillis, new RepoLock.WaitObserver() {
            @Override
            public void waiting(long warn) {
                r.notifyEvent(HgEvent.Kind.WARNING, null, "waiting for lock on " + (kind.equals("wlock") ? "working directory" : "repository"),
                        Map.of("lock.kind", kind, "lock.seconds", Long.toString(warn / 1000)));
            }

            @Override
            public void acquired(long waited) {
                long secs = waited / 1000;
                r.notifyEvent(HgEvent.Kind.WARNING, null, "got lock after " + secs + " seconds",
                        Map.of("lock.kind", kind, "lock.seconds", Long.toString(secs)));
            }
        }, cancelled);
    }
}
