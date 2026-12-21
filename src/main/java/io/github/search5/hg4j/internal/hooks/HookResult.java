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

import org.jspecify.annotations.Nullable;
import java.util.List;

/**
 * Result of running the hooks of one type.
 *
 * @param rejected the operation must be cancelled (a hook of a rejectable type failed)
 * @param message text of the rejection, such as {@code <name> hook exited with status <n>}; {@code null} if not rejected
 * @param reason reason given by an {@code HgHookAbortException}, otherwise {@code null}
 * @param cause any other exception; kept only as the cause and never put in a text; {@code null} if none
 * @param warnings warnings (failure of a post hook, post python hooks, unregistered java hooks)
 * @param ran names of the hooks that actually ran, in order
 * @param shell the rejection comes from the failure of a shell hook (false for rejections by Java hooks and by the output limit)
 */
public record HookResult(boolean rejected, @Nullable String message, @Nullable String reason, @Nullable Throwable cause,
        List<String> warnings, List<String> ran, boolean shell) {
    /**
     * Returns the text to report to the client.
     *
     * @return the reason if a Java hook gave one, otherwise {@link #message()}
     */
    public @Nullable String abortText() {
        return reason != null ? reason : message;
    }
}
