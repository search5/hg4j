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

import io.github.search5.hg4j.hooks.HgHooks;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;

/**
 * The meaning of a {@code pushkey} command request: namespace, key, old value and new value (texts, UTF-8).
 *
 * @apiNote Builder style: the setters return the request itself. Not thread safe.
 */
public final class PushkeyRequest {
    final String namespace;
    final byte[] key;
    final String oldValue;
    final String newValue;
    PushOrigin origin = PushOrigin.LOCAL;
    @Nullable HgHooks hooks;
    BooleanSupplier cancelled = () -> false;
    boolean unknownKeyNote = true;

    /**
     * Creates a request.
     *
     * @param namespace the key namespace, for example {@code bookmarks}, {@code phases} or {@code obsolete}
     * @param key the key as raw bytes (copied)
     * @param oldValue the expected old value; empty when the key is new
     * @param newValue the new value; empty to delete
     */
    public PushkeyRequest(String namespace, byte[] key, String oldValue, String newValue) {
        this.namespace = namespace;
        this.key = key.clone();
        this.oldValue = oldValue;
        this.newValue = newValue;
    }

    /**
     * Chooses whether the reply to an unknown key of the {@code obsolete} namespace carries an {@code unknown key:} text.
     *
     * @param note true to add the text (default); the SSH transport does not add it, as Mercurial 7.2 does not
     * @return this request
     */
    public PushkeyRequest unknownKeyNote(boolean note) {
        this.unknownKeyNote = note;
        return this;
    }

    /**
     * Sets where the request came from.
     *
     * @param origin the origin, used for {@code HG_URL} and the user
     * @return this request
     */
    public PushkeyRequest origin(PushOrigin origin) {
        this.origin = origin;
        return this;
    }

    /**
     * Sets the hooks to run around the change.
     *
     * @param hooks the hooks, or {@code null} for none
     * @return this request
     */
    public PushkeyRequest hooks(@Nullable HgHooks hooks) {
        this.hooks = hooks;
        return this;
    }

    /**
     * Sets the cancellation probe that is checked while waiting for the lock.
     *
     * @param cancelled returns true to stop waiting and refuse the request; the default never cancels
     * @return this request
     */
    public PushkeyRequest cancelled(BooleanSupplier cancelled) {
        this.cancelled = cancelled;
        return this;
    }
}
