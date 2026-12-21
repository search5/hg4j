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
package io.github.search5.hg4j.internal.write;

import java.io.IOException;
import java.io.InputStream;

/**
 * A text that can be opened again: the stored text, including the copy-metadata header when there is one. It is the input of the
 * path that writes a new revision without holding the whole text on the heap ({@link StoreWriter#addRevisionStream}).
 *
 * @apiNote Every {@link #open()} must return the same bytes from the start: the hash, the delta and the write each read the text
 *     once.
 */
@FunctionalInterface
public interface TextSource {
    /**
     * Opens the text from its start.
     *
     * @return a new stream; the caller closes it
     * @throws IOException if the text cannot be opened
     */
    InputStream open() throws IOException;
}
