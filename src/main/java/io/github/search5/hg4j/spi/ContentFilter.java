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
package io.github.search5.hg4j.spi;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Content filter callback for commit input. It is used only from the working form to the stored form (encode), so
 * there is no direction argument.
 *
 * <p>Filters exist only on the input of the commit command (not for merge, archive or queries). If the request does
 * not turn them on, the received bytes are stored as they are. The output is also input content, so it follows the
 * stream rules.
 *
 * @apiNote Called for each input file of a commit whose path matches the rule's pattern, on the calling thread and
 *     <b>while the commit holds the repository's locks</b> (they are held for the whole request), so a filter must not
 *     wait for long or use the same repository. Each call is independent. The streams are not closed by the filter (the
 *     caller closes them).
 * @apiNote An exception thrown by the filter is reported as {@code HgRejectedException} of kind {@code FILTER}. The
 *     {@code [encode]}, {@code [decode]} and {@code [patterns]} sections of the configuration are not read.
 */
@FunctionalInterface
public interface ContentFilter {

    /**
     * Converts the content of one file.
     *
     * @param path repository-relative path
     * @param in the content in working form
     * @param out where to write the content to store
     * @throws IOException if reading or writing fails
     */
    void apply(String path, InputStream in, OutputStream out) throws IOException;
}
