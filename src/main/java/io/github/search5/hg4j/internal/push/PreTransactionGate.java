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
package io.github.search5.hg4j.internal.push;

import io.github.search5.hg4j.OperationKind;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.internal.hooks.TransactionContexts;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.write.WriteSupport;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Calls the application's {@code preTransaction} hook once, before the repository is changed.
 *
 * <p>Wire reception ({@code unbundle}, {@code pushkey}, {@code putlfile}) and the LFS object PUT use it with the same
 * environment ({@code HG_SOURCE=serve} and {@code HG_URL}). When no hook is registered the gate lets the request pass.
 */
public final class PreTransactionGate {
    private PreTransactionGate() {}

    /**
     * Runs the {@code preTransaction} hook.
     *
     * @param repo the open repository
     * @param hooks the application's hooks; {@code null} for none
     * @param kind the kind of operation that is about to run
     * @param url the value for {@code HG_URL}
     * @return true when the hook rejected the operation
     */
    public static boolean rejected(OpenRepo repo, @Nullable HgHooks hooks, OperationKind kind, String url) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("HG_SOURCE", "serve");
        env.put("HG_URL", url);
        return TransactionContexts.fire(WriteSupport.runner(repo, hooks), kind, env).rejected();
    }
}
