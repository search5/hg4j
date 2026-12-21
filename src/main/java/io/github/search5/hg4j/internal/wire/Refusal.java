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

/**
 * A refusal whose text is shown to the client (the {@code err} response). Raised inside a {@code batch}, it turns the whole
 * batch into this refusal.
 *
 * @implNote The text is ISO-8859-1 bytes. The exception carries no stack trace.
 */
final class Refusal extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final transient byte[] text;

    /** Creates a refusal; {@code text} is what the client sees. */
    Refusal(String text) {
        super("refused", null, false, false);
        this.text = text.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    /** Returns a copy of the text bytes. */
    byte[] text() {
        return text.clone();
    }
}
