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

import io.github.search5.hg4j.OperationKind;
import io.github.search5.hg4j.internal.hooks.HookRunner;
import java.io.OutputStream;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;

/**
 * The hook set attached to a write operation. Locks and transactions call the lock hooks ({@code prewlock},
 * {@code prelock}) and the transaction hooks ({@code pretxnopen}, {@code pretxnclose}, {@code txnclose}, {@code txnabort})
 * directly through it.
 *
 * @param runner the runner that executes the hooks; it is rebound to {@code cancelled}, so shell hooks see the same
 *     cancellation
 * @param common the values added to every transaction hook (for example {@code HG_SOURCE}, {@code HG_URL})
 * @param out where the hook output goes
 * @param preTransaction the kind of write reported to the application {@code preTransaction} hook, or {@code null}. When
 *     set, the hook runs once before the outermost lock is taken. The server receive path is {@code null} here because it
 *     calls that hook where the request is received
 * @param cancelled the cancellation and deadline check polled while waiting for locks (and right after taking them) and while
 *     a shell hook runs; when it turns true the wait stops with {@code CANCELLED}. {@code null} for none, so the wait is bounded
 *     only by the lock wait limit
 */
public record TxnHooks(HookRunner runner, Map<String, String> common, OutputStream out, @Nullable OperationKind preTransaction,
        @Nullable BooleanSupplier cancelled) {
    /** Canonical constructor; binds the cancellation check to the hook runner. */
    public TxnHooks {
        runner = runner.withCancel(cancelled); // shell hooks see the same cancellation
    }

    /**
     * Creates a hook set without a cancellation check.
     *
     * @param runner the hook runner
     * @param common the values added to every transaction hook
     * @param out where the hook output goes
     * @param preTransaction the write kind for the application hook, or {@code null}
     */
    public TxnHooks(HookRunner runner, Map<String, String> common, OutputStream out, @Nullable OperationKind preTransaction) {
        this(runner, common, out, preTransaction, null);
    }

    /**
     * Creates a hook set without a {@code preTransaction} kind and without cancellation.
     *
     * @param runner the hook runner
     * @param common the values added to every transaction hook
     * @param out where the hook output goes
     */
    public TxnHooks(HookRunner runner, Map<String, String> common, OutputStream out) {
        this(runner, common, out, null, null);
    }

    /**
     * Creates a hook set with no common values, discarded output, no {@code preTransaction} kind and no cancellation.
     *
     * @param runner the hook runner
     */
    public TxnHooks(HookRunner runner) {
        this(runner, Map.of(), OutputStream.nullOutputStream(), null, null);
    }

    /**
     * Returns a copy with the write kind for the application {@code preTransaction} hook (the gate of local write commands).
     *
     * @param kind the write kind, or {@code null}
     * @return the new hook set
     */
    public TxnHooks forOperation(@Nullable OperationKind kind) {
        return new TxnHooks(runner, common, out, kind, cancelled);
    }

    /**
     * Returns a copy with the cancellation and deadline check used while waiting for locks.
     *
     * @param cancelled the check, or {@code null}
     * @return the new hook set
     */
    public TxnHooks withCancel(@Nullable BooleanSupplier cancelled) {
        return new TxnHooks(runner, common, out, preTransaction, cancelled);
    }
}
