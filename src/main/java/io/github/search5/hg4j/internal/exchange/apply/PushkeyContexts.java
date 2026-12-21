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
package io.github.search5.hg4j.internal.exchange.apply;

import io.github.search5.hg4j.hooks.HookPoint;
import io.github.search5.hg4j.hooks.PushkeyContext;
import java.util.Map;
import java.util.function.Supplier;

/** Builds the pushkey context handed to application hooks; its values equal the {@code HG_*} environment of the hook. */
public final class PushkeyContexts {
    private PushkeyContexts() {}

    /**
     * Creates a context.
     *
     * @param point the hook point
     * @param env the hook environment ({@code HG_NAMESPACE}, {@code HG_KEY}, {@code HG_OLD}, {@code HG_NEW})
     * @param repository supplies the repository handle when the hook asks for it
     * @return the context; missing values read as empty strings
     */
    public static PushkeyContext of(HookPoint point, Map<String, String> env, Supplier<io.github.search5.hg4j.api.Hg> repository) {
        Map<String, String> copy = io.github.search5.hg4j.internal.hooks.HookKinds.contextEnv(env, io.github.search5.hg4j.internal.hooks.HookKinds.nameOf(point));
        return new PushkeyContext() {
            @Override
            public HookPoint point() {
                return point;
            }

            @Override
            public io.github.search5.hg4j.api.Hg repository() {
                return repository.get();
            }

            @Override
            public Map<String, String> env() {
                return copy;
            }

            @Override
            public String namespace() {
                return copy.getOrDefault("HG_NAMESPACE", "");
            }

            @Override
            public String key() {
                return copy.getOrDefault("HG_KEY", "");
            }

            @Override
            public String oldValue() {
                return copy.getOrDefault("HG_OLD", "");
            }

            @Override
            public String newValue() {
                return copy.getOrDefault("HG_NEW", "");
            }
        };
    }
}
