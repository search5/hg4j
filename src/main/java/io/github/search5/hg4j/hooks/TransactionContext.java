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
package io.github.search5.hg4j.hooks;

import io.github.search5.hg4j.OperationKind;

/**
 * Context of {@link HookPoint#PRE_TRANSACTION}, an optional extension.
 *
 * @apiNote Called once per write request, before the lock is taken. If the hook returns {@code false} or
 *     throws, nothing is changed.
 */
public interface TransactionContext extends HookContext {

    /**
     * Returns the kind of the write request.
     *
     * @return one of {@code UNBUNDLE}, {@code PUSHKEY}, {@code PUTLFILE}, {@code LFS_UPLOAD}
     */
    OperationKind operation();
}
