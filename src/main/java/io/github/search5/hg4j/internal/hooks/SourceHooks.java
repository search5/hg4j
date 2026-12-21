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

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.txn.TxnException;
import io.github.search5.hg4j.internal.write.WriteSupport;
import java.io.IOException;
import java.io.OutputStream;
import java.util.HexFormat;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;

/**
 * Runs the hooks of a source repository for operations that read a repository as their source (creating a bundle, pulling
 * from a local source).
 *
 * <p>If {@code preoutgoing} rejects, the operation fails; {@code outgoing} does not affect the result. There is no
 * {@code HG_URL}.
 */
public final class SourceHooks {
    private SourceHooks() {}

    /**
     * Runs {@code preoutgoing}; if it rejects, throws {@link TxnException} with kind {@link HgErrorKind#HOOK}. Hook output goes to the log.
     *
     * @param source source repository
     * @param hooks request hooks, or {@code null}
     * @param hookSource value of {@code HG_SOURCE}
     * @throws IOException if the hook cannot be run
     */
    public static void preoutgoing(OpenRepo source, @Nullable HgHooks hooks, String hookSource) throws IOException {
        preoutgoing(source, hooks, hookSource, new HookLog(), null);
    }

    /**
     * Same, passing the application's cancellation on to the hook.
     *
     * @param source source repository
     * @param hooks request hooks, or {@code null}
     * @param hookSource value of {@code HG_SOURCE}
     * @param cancelled cancellation of the request, or {@code null}
     * @throws IOException if the hook cannot be run
     */
    public static void preoutgoing(OpenRepo source, @Nullable HgHooks hooks, String hookSource, @Nullable BooleanSupplier cancelled)
            throws IOException {
        preoutgoing(source, hooks, hookSource, new HookLog(), cancelled);
    }

    /**
     * Same, collecting the hook output in {@code hookOut} (the server sends it over the SSH error channel).
     *
     * @param source source repository
     * @param hooks request hooks, or {@code null}
     * @param hookSource value of {@code HG_SOURCE}
     * @param hookOut receiver of the hook output
     * @param cancelled cancellation of the request, or {@code null}
     * @throws IOException if the hook cannot be run
     */
    public static void preoutgoing(OpenRepo source, @Nullable HgHooks hooks, String hookSource, OutputStream hookOut,
            @Nullable BooleanSupplier cancelled) throws IOException {
        HookRunner runner = WriteSupport.runner(source, hooks).withCancel(cancelled);
        HookResult r = runner.run("preoutgoing", Map.of("HG_SOURCE", hookSource), null, hookOut);
        if (r.rejected()) {
            throw new TxnException(HgErrorKind.HOOK, r.message() == null ? "preoutgoing hook failed" : r.message(), null,
                    r.cause());
        }
    }

    /**
     * Runs {@code outgoing}; a failure does not affect the result. If {@code firstNode} is {@code null} the zero node is used (as for a fork).
     *
     * @param source source repository
     * @param hooks request hooks, or {@code null}
     * @param hookSource value of {@code HG_SOURCE}
     * @param firstNode first outgoing node, or {@code null} for the zero node
     */
    public static void outgoing(OpenRepo source, @Nullable HgHooks hooks, String hookSource, byte @Nullable [] firstNode) {
        outgoing(source, hooks, hookSource, firstNode, new HookLog(), null);
    }

    /**
     * Same, collecting the hook output in {@code hookOut} (sent over the SSH error channel).
     *
     * @param source source repository
     * @param hooks request hooks, or {@code null}
     * @param hookSource value of {@code HG_SOURCE}
     * @param firstNode first outgoing node, or {@code null} for the zero node
     * @param hookOut receiver of the hook output
     * @param cancelled cancellation of the request, or {@code null}
     */
    public static void outgoing(OpenRepo source, @Nullable HgHooks hooks, String hookSource, byte @Nullable [] firstNode,
            OutputStream hookOut, @Nullable BooleanSupplier cancelled) {
        try {
            HookRunner runner = WriteSupport.runner(source, hooks).withCancel(cancelled);
            String node = firstNode == null ? "0".repeat(40) : HexFormat.of().formatHex(firstNode);
            runner.run("outgoing", Map.of("HG_NODE", node, "HG_SOURCE", hookSource), null, hookOut);
        } catch (IOException | RuntimeException e) {
            // a failure of outgoing does not affect the result
        }
    }
}
