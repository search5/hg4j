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
package io.github.search5.hg4j.internal.common;

import java.util.regex.Pattern;

/** Compiles regular expressions embedded in patterns and words the error message for the pattern kind. */
final class PyRegexCache {
    private PyRegexCache() {}

    /**
     * Compiles a Python-style regular expression given as ISO-8859-1 text.
     *
     * @param latin1Body expression text
     * @param kind pattern kind used in the error message
     * @throws HgInputException {@code RESOURCE} errors are passed through; any other failure becomes {@code INVALID_PATTERN}
     */
    static Pattern compile(String latin1Body, String kind) {
        try {
            return PyRegex.compile(latin1Body);
        } catch (HgInputException e) {
            if (e.kind() == HgInputException.Kind.RESOURCE) {
                throw e;
            }
            throw HgInputException.invalid("invalid pattern (" + kind + "): " + latin1Body);
        }
    }
}
