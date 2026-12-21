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
package io.github.search5.hg4j.internal.config;

import io.github.search5.hg4j.internal.error.RepoFormatException;

/**
 * Parses a piece of configuration text that does not come from a configuration file, such as a {@code .hglfs} file stored
 * inside a repository, with the same syntax as a configuration file.
 *
 * @implNote One difference from file parsing: {@code %include} never opens a file but is a syntax error, as in Mercurial 7.2.
 *     A lone {@code \r} ends a line here and in configuration files alike (observed on Mercurial 7.2 for both).
 */
public final class ConfigText {
    private ConfigText() {}

    /**
     * Parses one configuration text.
     *
     * @param text the text; bytes decoded as ISO-8859-1 are acceptable
     * @param name the name used in error messages
     * @return the parsed settings
     * @throws RepoFormatException with kind {@code CONFIG} when the syntax is invalid
     */
    public static ConfigSet parse(String text, String name) throws RepoFormatException {
        return ConfigFileReader.parseText(text, name);
    }
}
