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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Supplier of file content to be committed.
 *
 * <p>It is a supplier rather than a single {@code InputStream} because the same content may need to be read
 * twice (filtering and size checks). Small content is created with {@link #of(byte[])}; from Kotlin,
 * {@code FileContent.of(bytes)} or a lambda (SAM conversion) works.
 *
 * @apiNote Each {@link #open()} call must return a new stream positioned at the start; the caller closes it.
 */
@FunctionalInterface
public interface FileContent {

    /**
     * Opens the content from the beginning.
     *
     * @apiNote If reading fails, the writing command ends with {@code HgRepositoryException} of kind
     *     {@code IO}.
     * @return a new stream; the caller closes it
     * @throws IOException if the content cannot be opened
     */
    InputStream open() throws IOException;

    /**
     * Creates a supplier over an in-memory byte array.
     *
     * @apiNote The array is not copied, so the caller must not modify it afterwards.
     * @param bytes the content
     * @return a supplier returning a new stream over {@code bytes} on each call
     */
    static FileContent of(byte[] bytes) {
        return () -> new ByteArrayInputStream(bytes);
    }
}
