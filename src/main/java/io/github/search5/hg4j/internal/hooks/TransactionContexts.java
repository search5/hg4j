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

import io.github.search5.hg4j.OperationKind;
import io.github.search5.hg4j.hooks.HookPoint;
import io.github.search5.hg4j.hooks.TransactionContext;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Builds the context for the application's {@code preTransaction} hook.
 *
 * <p>The hook is called once before every request that changes the repository, before the change. The {@code operation} key of
 * {@code env} is one of {@code unbundle}, {@code pushkey}, {@code putlfile}, and {@code lfs-upload}.
 */
public final class TransactionContexts {
    private TransactionContexts() {}

    /**
     * Returns the value of the {@code operation} key.
     *
     * @param kind operation kind
     * @return the operation name
     */
    public static String operationName(OperationKind kind) {
        return switch (kind) {
            case UNBUNDLE -> "unbundle";
            case PUSHKEY -> "pushkey";
            case PUTLFILE -> "putlfile";
            case LFS_UPLOAD -> "lfs-upload";
            default -> kind.name().toLowerCase(java.util.Locale.ROOT);
        };
    }

    /**
     * Runs the application's {@code preTransaction} hook once, before locks and transaction. Without a registered hook it passes.
     *
     * @return a result whose {@link HookResult#rejected()} is true if the hook rejected
     * @param runner hook runner
     * @param kind operation kind
     * @param base the base environment values
     */
    public static HookResult fire(HookRunner runner, OperationKind kind, Map<String, String> base) {
        return runner.runJavaPoint(HookPoint.PRE_TRANSACTION, of(kind, base));
    }

    /**
     * Creates the context.
     *
     * @implNote {@code repository()} throws {@link IllegalStateException}: this hook point has no repository view.
     * @param kind operation kind
     * @param base the base environment values
     * @return the context, with an immutable copy of the environment
     */
    public static TransactionContext of(OperationKind kind, Map<String, String> base) {
        Map<String, String> env = new LinkedHashMap<>(base);
        env.put("operation", operationName(kind));
        Map<String, String> copy = Map.copyOf(env);
        return new TransactionContext() {
            @Override
            public HookPoint point() {
                return HookPoint.PRE_TRANSACTION;
            }

            @Override
            public io.github.search5.hg4j.api.Hg repository() {
                throw new IllegalStateException("this hook has no repository view in this version");
            }

            @Override
            public Map<String, String> env() {
                return copy;
            }

            @Override
            public OperationKind operation() {
                return kind;
            }
        };
    }
}
