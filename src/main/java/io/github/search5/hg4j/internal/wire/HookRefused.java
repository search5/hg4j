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
package io.github.search5.hg4j.internal.wire;

import java.io.ByteArrayOutputStream;

/**
 * Thrown when the pre-hook of a read request ({@code prelistkeys}) rejects it.
 *
 * @apiNote Over SSH the transport writes the hook output and {@code abort: <text>} to the error channel and ends the session.
 *     Over HTTP the response is an ordinary {@code fail}.
 */
public final class HookRefused extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final transient ByteArrayOutputStream output;

    /** Creates the exception with the rejection text and the output the hook produced. */
    HookRefused(String message, ByteArrayOutputStream output) {
        super(message, null, false, false);
        this.output = output;
    }

    /**
     * Returns the output of the rejecting hook.
     *
     * @return the output bytes
     */
    public byte[] output() {
        return output.toByteArray();
    }
}
