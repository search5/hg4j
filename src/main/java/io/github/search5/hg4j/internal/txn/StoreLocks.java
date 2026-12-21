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

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.hooks.HookResult;
import io.github.search5.hg4j.internal.hooks.LockHooks;
import io.github.search5.hg4j.internal.hooks.TransactionContexts;
import io.github.search5.hg4j.internal.store.RepoLayout;
import java.nio.file.Path;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Holds the working-directory lock ({@code .hg/wlock}) and the store lock ({@code store/lock}) together, or only the store lock
 * when created by {@code acquireStoreOnly}.
 *
 * <p>When both are held, they are always taken in the same order, {@code wlock} first and store lock second, and released in the opposite
 * order, which rules out lock-order deadlocks between writers. Both locks are re-entrant for the thread that holds them.
 *
 * @apiNote Must be closed (try-with-resources). Not thread safe; the locks belong to the acquiring thread.
 * @implNote Acquisition goes through {@link RepoLock}, which waits by polling, so every failure mode ({@code LOCKED} on
 *     timeout, {@code CANCELLED} on cancellation or interrupt, {@code IO} on file-system errors) comes from there.
 */
public final class StoreLocks implements AutoCloseable {
    private final @Nullable RepoLock wlock;
    private final RepoLock storeLock;

    private StoreLocks(@Nullable RepoLock wlock, RepoLock storeLock) {
        this.wlock = wlock;
        this.storeLock = storeLock;
    }

    /** Returns the file of the working-directory lock. */
    static Path wlockFile(RepoLayout layout) {
        return layout.hgDir().resolve("wlock");
    }

    /** Returns the file of the store lock. */
    static Path storeLockFile(RepoLayout layout) {
        return layout.storeDir().resolve("lock");
    }

    /**
     * Acquires both locks, running the lock hooks around them: {@code prewlock}, then {@code wlock}, then {@code prelock}, then
     * the store lock.
     *
     * @param layout the repository
     * @param waitMillis the longest wait for each lock in milliseconds; negative waits without limit, zero does not wait
     * @param hooks the hook set, or {@code null} to take the locks without hooks
     * @return the held locks; the caller must close them
     * @throws TxnException of kind {@code HOOK} when a hook rejects or fails (any lock already taken is released first),
     *     {@code LOCKED}, {@code CANCELLED} or {@code IO} from the lock acquisition
     * @apiNote A hook runs once, before the wait, and not for a lock this thread already holds (re-entry). The
     *     {@code preTransaction} hook of the application, if configured in {@code hooks}, runs before even the lock hooks, and
     *     only for the outermost write (when this thread holds neither lock); a rejection opens neither a lock nor a
     *     transaction. Cancellation is checked while waiting and once more right after both locks are held, so nothing is
     *     written after a cancellation.
     * @implNote A lock already held by this thread is not taken through the hook sequence; it is re-taken afterwards without
     *     waiting, which only increments its re-entry count. If anything fails after the first lock was taken, the locks are
     *     released in reverse order.
     */
    public static StoreLocks acquire(RepoLayout layout, long waitMillis, @Nullable TxnHooks hooks) throws TxnException {
        if (hooks == null) {
            return acquire(layout, waitMillis);
        }
        LockWait notice = LockWait.of(hooks, waitMillis);
        Path wf = wlockFile(layout);
        Path sf = storeLockFile(layout);
        if (hooks.preTransaction() != null && !RepoLock.heldByCurrentThread(wf) && !RepoLock.heldByCurrentThread(sf)) {
            // once per outermost write, before the lock hooks; a rejection opens neither lock nor transaction
            HookResult r = TransactionContexts.fire(hooks.runner(), hooks.preTransaction(), Map.of());
            if (r.rejected()) {
                throw new TxnException(HgErrorKind.HOOK, String.valueOf(r.message()), null, r.cause());
            }
        }
        RepoLock[] got = new RepoLock[2];
        LockHooks.Acquirer a = new LockHooks.Acquirer() {
            @Override
            public void acquireWlock() throws TxnException {
                got[0] = notice.acquire(wf, "wlock");
            }

            @Override
            public void acquireStoreLock() throws TxnException {
                got[1] = notice.acquire(sf, "lock");
            }

            @Override
            public void releaseWlock() {
                got[0].close();
            }
        };
        try {
            LockHooks.acquireBoth(hooks.runner(), RepoLock.heldByCurrentThread(wf), RepoLock.heldByCurrentThread(sf), a,
                    hooks.out());
        } catch (LockHooks.Rejected e) {
            throw new TxnException(HgErrorKind.HOOK, e.getMessage());
        } catch (TxnException e) {
            throw e;
        } catch (Exception e) {
            throw new TxnException(HgErrorKind.IO, "lock hook failed", null, e);
        }
        // locks already held (re-entry) were skipped by the hook sequence; take them again here without waiting
        try {
            if (got[0] == null) {
                got[0] = notice.acquire(wf, "wlock");
            }
            if (got[1] == null) {
                got[1] = notice.acquire(sf, "lock");
            }
            if (notice.isCancelled()) { // check once more after acquiring so that nothing is written after a cancel
                throw new TxnException(HgErrorKind.CANCELLED, "cancelled");
            }
        } catch (TxnException | RuntimeException e) {
            for (int i = 1; i >= 0; i--) {
                if (got[i] != null) {
                    got[i].close();
                }
            }
            throw e;
        }
        return new StoreLocks(got[0], got[1]);
    }

    /**
     * Acquires only the store lock, running only the {@code prelock} hook before it; no {@code prewlock} hook runs and the
     * working-directory lock is not taken.
     *
     * @param layout the repository
     * @param waitMillis the longest wait in milliseconds; negative waits without limit, zero does not wait
     * @param hooks the hook set, or {@code null} to take the lock without hooks
     * @return the held lock; the caller must close it
     * @throws TxnException of kind {@code HOOK} when a hook rejects, {@code LOCKED}, {@code CANCELLED} or {@code IO} from the
     *     lock acquisition
     * @apiNote This is the lock scope of a local {@code phase} move, which writes only store files (as Mercurial 7.2 does).
     *     Everything else that writes the repository keeps using {@link #acquire(RepoLayout, long, TxnHooks)}. The
     *     {@code preTransaction} hook of the application runs as there, for the outermost write only, before the lock hook.
     * @implNote Because the working-directory lock is never requested here, the lock order (working-directory lock first,
     *     store lock second) of the other writers cannot be inverted by this method, so it cannot take part in a deadlock. A
     *     store lock already held by this thread is taken again without waiting and without the hook.
     */
    public static StoreLocks acquireStoreOnly(RepoLayout layout, long waitMillis, @Nullable TxnHooks hooks) throws TxnException {
        Path sf = storeLockFile(layout);
        if (hooks == null) {
            return new StoreLocks(null, RepoLock.acquire(sf, waitMillis));
        }
        LockWait notice = LockWait.of(hooks, waitMillis);
        if (hooks.preTransaction() != null && !RepoLock.heldByCurrentThread(wlockFile(layout)) && !RepoLock.heldByCurrentThread(sf)) {
            HookResult r = TransactionContexts.fire(hooks.runner(), hooks.preTransaction(), Map.of());
            if (r.rejected()) {
                throw new TxnException(HgErrorKind.HOOK, String.valueOf(r.message()), null, r.cause());
            }
        }
        RepoLock[] got = new RepoLock[1];
        LockHooks.Acquirer a = new LockHooks.Acquirer() {
            @Override
            public void acquireWlock() {
                throw new IllegalStateException("the working-directory lock is not taken here");
            }

            @Override
            public void acquireStoreLock() throws TxnException {
                got[0] = notice.acquire(sf, "lock");
            }

            @Override
            public void releaseWlock() {
                // never taken here
            }
        };
        try {
            LockHooks.acquireStoreOnly(hooks.runner(), RepoLock.heldByCurrentThread(sf), a);
        } catch (LockHooks.Rejected e) {
            throw new TxnException(HgErrorKind.HOOK, e.getMessage());
        } catch (TxnException e) {
            throw e;
        } catch (Exception e) {
            throw new TxnException(HgErrorKind.IO, "lock hook failed", null, e);
        }
        try {
            if (got[0] == null) {
                got[0] = notice.acquire(sf, "lock"); // already held by this thread: re-entry without waiting
            }
            if (notice.isCancelled()) {
                throw new TxnException(HgErrorKind.CANCELLED, "cancelled");
            }
        } catch (TxnException | RuntimeException e) {
            if (got[0] != null) {
                got[0].close();
            }
            throw e;
        }
        return new StoreLocks(null, got[0]);
    }

    /**
     * Acquires both locks without hooks, stopping the wait when {@code cancelled} becomes true.
     *
     * @param layout the repository
     * @param waitMillis the longest wait for each lock in milliseconds; negative waits without limit
     * @param cancelled polled while waiting and once after both locks are held (a channel for deadlines and cancellation)
     * @return the held locks
     * @throws TxnException of kind {@code CANCELLED} when {@code cancelled} turned true, {@code LOCKED} on timeout, or
     *     {@code IO}; no lock is held after a failure
     */
    public static StoreLocks acquireCancellable(RepoLayout layout, long waitMillis, java.util.function.BooleanSupplier cancelled)
            throws TxnException {
        RepoLock w = RepoLock.acquire(wlockFile(layout), waitMillis, -1, null, cancelled);
        try {
            RepoLock st = RepoLock.acquire(storeLockFile(layout), waitMillis, -1, null, cancelled);
            try {
                if (cancelled.getAsBoolean()) {
                    throw new TxnException(HgErrorKind.CANCELLED, "cancelled");
                }
            } catch (TxnException | RuntimeException e) {
                st.close();
                throw e;
            }
            return new StoreLocks(w, st);
        } catch (TxnException | RuntimeException e) {
            w.close();
            throw e;
        }
    }

    /** Acquires both locks with no hooks, no cancellation and no wait notice. */
    static StoreLocks acquire(RepoLayout layout, long waitMillis) throws TxnException {
        RepoLock w = RepoLock.acquire(wlockFile(layout), waitMillis);
        try {
            return new StoreLocks(w, RepoLock.acquire(storeLockFile(layout), waitMillis));
        } catch (TxnException | RuntimeException e) {
            w.close();
            throw e;
        }
    }

    /**
     * Tells whether acquiring either lock broke a stale lock left by a dead process.
     *
     * @return {@code true} if a stale lock was broken
     */
    public boolean brokeStale() {
        return wlock != null && wlock.brokeStale() || storeLock.brokeStale();
    }

    /** Releases the store lock first and then the working-directory lock (if one was taken), even if the first release fails. */
    @Override
    public void close() {
        try {
            storeLock.close();
        } finally {
            if (wlock != null) {
                wlock.close();
            }
        }
    }
}
