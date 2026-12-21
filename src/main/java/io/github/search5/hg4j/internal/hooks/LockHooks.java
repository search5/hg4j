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
package io.github.search5.hg4j.internal.hooks;

import java.io.OutputStream;
import java.util.Map;

/**
 * Hooks that run just before locks are taken.
 *
 * <p>The order is {@code prewlock}, then the working-copy lock, then {@code prelock}, then the store lock. The hooks run once
 * before waiting starts (they have already run even if the wait ends with a timeout) and do not run where an already held lock is
 * taken again (re-entry). If a hook rejects, the working-copy lock that was already taken is released and {@link Rejected} is
 * thrown. Recover and rollback use the same path.
 */
public final class LockHooks {
    private LockHooks() {}

    /** The side that actually takes and releases the locks (the lock implementation). */
    public interface Acquirer {
        /**
         * Takes the working-copy lock.
         *
         * @throws Exception if the lock cannot be taken
         */
        void acquireWlock() throws Exception;

        /**
         * Takes the store lock.
         *
         * @throws Exception if the lock cannot be taken
         */
        void acquireStoreLock() throws Exception;

        /** Releases the working-copy lock. */
        void releaseWlock();
    }

    /** A hook refused to take the lock; nothing changed and the locks that were taken have been released. */
    public static final class Rejected extends Exception {
        private static final long serialVersionUID = 1L;

        /**
         * Creates the exception.
         *
         * @param message rejection text of the hook
         */
        public Rejected(String message) {
            super(message);
        }
    }

    /**
     * Takes both locks and discards hook output.
     *
     * @param hooks hook runner
     * @param wlockHeld true if the working-copy lock is already held
     * @param storeLockHeld true if the store lock is already held
     * @param a takes and releases the locks
     * @throws Exception as for the four-argument form
     */
    public static void acquireBoth(HookRunner hooks, boolean wlockHeld, boolean storeLockHeld, Acquirer a) throws Exception {
        acquireBoth(hooks, wlockHeld, storeLockHeld, a, OutputStream.nullOutputStream());
    }

    /**
     * Runs the lock hooks and takes the locks that are not held yet.
     *
     * @param hooks hook runner
     * @param wlockHeld true if the working-copy lock is already held by the caller
     * @param storeLockHeld true if the store lock is already held by the caller
     * @param a takes and releases the locks
     * @param out where hook output goes; where SSH has no place for it, the caller diverts it to the log
     * @throws Rejected if a hook rejects
     * @throws Exception any failure of taking a lock, after the working-copy lock taken here was released
     */
    public static void acquireBoth(HookRunner hooks, boolean wlockHeld, boolean storeLockHeld, Acquirer a, OutputStream out)
            throws Exception {
        boolean took = false;
        try {
            if (!wlockHeld) {
                fire(hooks, "prewlock", out);
                a.acquireWlock();
                took = true;
            }
            if (!storeLockHeld) {
                fire(hooks, "prelock", out);
                a.acquireStoreLock();
            }
        } catch (Exception e) {
            if (took) {
                a.releaseWlock();
            }
            throw e;
        }
    }

    /**
     * For a case that takes only the store lock (such as the final step of a stream clone): only {@code prelock} runs.
     *
     * @param hooks hook runner
     * @param storeLockHeld true if the store lock is already held
     * @param a takes the lock
     * @throws Rejected if the hook rejects
     * @throws Exception any failure of taking the lock
     */
    public static void acquireStoreOnly(HookRunner hooks, boolean storeLockHeld, Acquirer a) throws Exception {
        if (!storeLockHeld) {
            fire(hooks, "prelock", OutputStream.nullOutputStream());
            a.acquireStoreLock();
        }
    }

    private static void fire(HookRunner hooks, String type, OutputStream out) throws Exception {
        HookResult r = hooks.run(type, Map.of(), null, out);
        if (r.rejected()) {
            throw new Rejected(r.message());
        }
    }
}
