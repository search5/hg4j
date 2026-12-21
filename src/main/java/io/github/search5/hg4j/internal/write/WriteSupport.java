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
package io.github.search5.hg4j.internal.write;

import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.internal.config.ServerSettings;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import io.github.search5.hg4j.internal.hooks.HookResult;
import io.github.search5.hg4j.internal.hooks.HookRunner;
import io.github.search5.hg4j.internal.hooks.HookRuntime;
import io.github.search5.hg4j.internal.hooks.TransactionHooks;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.txn.TxnException;
import io.github.search5.hg4j.internal.txn.TxnHooks;
import java.io.IOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/** Helpers shared by the write operations: building the hook set, the lock wait time, and firing hooks with rejection. */
public final class WriteSupport {
    private WriteSupport() {}

    /**
     * Builds a hook runner from the repository configuration (including overrides), the environment hooks and the request hooks.
     *
     * @param repo open repository
     * @param requestHooks hooks supplied with the request, or {@code null}
     * @return the runner; the hook environment gets a default {@code PATH} if the process environment has none
     */
    public static HookRunner runner(OpenRepo repo, @Nullable HgHooks requestHooks) {
        Map<String, String> env = new LinkedHashMap<>(repo.environment().environmentVariables());
        env.putIfAbsent("PATH", "/usr/bin:/bin");
        HookRuntime rt = new HookRuntime(repo.layout().root(), env, repo.environment().hgExecutableForHooks(), repo.environment().hooks());
        return new HookRunner(repo.config().toConfigSet(), rt, requestHooks, repo);
    }

    /**
     * Builds the transaction hook set on top of {@link #runner}.
     *
     * @param repo open repository
     * @param requestHooks hooks supplied with the request, or {@code null}
     * @return the transaction hooks
     */
    public static TxnHooks hooks(OpenRepo repo, @Nullable HgHooks requestHooks) {
        return new TxnHooks(runner(repo, requestHooks), Map.of(), new io.github.search5.hg4j.internal.hooks.HookLog());
    }

    /**
     * Returns how long to wait for a lock.
     *
     * @param repo open repository
     * @param limits application limits, or {@code null}
     * @return wait in milliseconds: the smaller of {@code ui.timeout} and the application {@code lockTimeout}; whichever is set
     *     if only one is; a negative value from the configuration means no limit of its own
     * @throws IOException if {@code ui.timeout} is malformed
     */
    public static long lockWait(OpenRepo repo, @Nullable HgLimits limits) throws IOException {
        Duration d = limits == null ? null : limits.lockTimeout();
        return new ServerSettings(repo.config().toConfigSet()).lockWaitMillis(d);
    }

    /**
     * Fires a hook that may reject the operation.
     *
     * @param th transaction hooks
     * @param type hook type name
     * @param env hook environment variables
     * @throws IOException a {@link TxnException} of kind {@link HgErrorKind#HOOK} if the hook rejects or the hook configuration is
     *     invalid
     */
    public static void fireRejectable(TransactionHooks th, String type, Map<String, String> env) throws IOException {
        HookResult r;
        try {
            r = th.fire(type, env, null);
        } catch (RepoFormatException e) {
            throw new TxnException(HgErrorKind.HOOK, "invalid hook configuration", null, e);
        }
        if (r.rejected()) {
            throw new TxnException(HgErrorKind.HOOK, String.valueOf(r.message()), null, r.cause());
        }
    }

    /**
     * Fires a post-operation hook; a failing hook does not undo or stop anything.
     *
     * @param th transaction hooks
     * @param type hook type name
     * @param env hook environment variables
     * @throws IOException a {@link TxnException} of kind {@link HgErrorKind#HOOK} only if the hook configuration is invalid
     */
    public static void fireQuiet(TransactionHooks th, String type, Map<String, String> env) throws IOException {
        try {
            th.fire(type, env, null);
        } catch (RepoFormatException e) {
            throw new TxnException(HgErrorKind.HOOK, "invalid hook configuration", null, e);
        }
    }
}
