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
package io.github.search5.hg4j;

import org.jspecify.annotations.Nullable;

/** Implementation of {@link OpenOptions}: immutable, each setter returns a new value. */
final class OpenOptionsImpl extends OpenOptions {
    static final OpenOptionsImpl DEFAULTS = new OpenOptionsImpl(null, null, HgScope.VISIBLE, false);

    private final @Nullable HgEnvironment environment;
    private final @Nullable String displayName;
    private final HgScope scope;
    private final boolean evolution;

    private OpenOptionsImpl(@Nullable HgEnvironment environment, @Nullable String displayName, HgScope scope, boolean evolution) {
        this.evolution = evolution;
        this.environment = environment;
        this.displayName = displayName;
        this.scope = scope;
    }

    @Override
    public OpenOptions environment(@Nullable HgEnvironment env) {
        return new OpenOptionsImpl(env, displayName, scope, evolution);
    }

    @Override
    public OpenOptions displayName(@Nullable String name) {
        return new OpenOptionsImpl(environment, name, scope, evolution);
    }

    @Override
    public OpenOptions scope(HgScope newScope) {
        return new OpenOptionsImpl(environment, displayName, java.util.Objects.requireNonNull(newScope), evolution);
    }

    @Override
    public OpenOptions evolutionExchange(boolean enabled) {
        return new OpenOptionsImpl(environment, displayName, scope, enabled);
    }

    @Override
    public boolean evolutionExchange() {
        return evolution;
    }

    @Override
    public @Nullable HgEnvironment environment() {
        return environment;
    }

    @Override
    public @Nullable String displayName() {
        return displayName;
    }

    @Override
    public HgScope scope() {
        return scope;
    }
}
