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
import io.github.search5.hg4j.errors.HgRepositoryException;
import java.util.List;
import java.util.Set;

/**
 * Read-only view of the effective configuration, returned by {@code hg.config()}.
 *
 * <p>Values come from the configuration files and from the overrides of the {@link HgEnvironment}.
 * The view never modifies the repository.
 *
 * @apiNote Overrides set on the {@link HgEnvironment} win over every configuration file. A repository's
 *     {@code .hg/hgrc} cannot change values the application set in code (trust boundary).
 * @apiNote A value that cannot be interpreted as the requested type raises
 *     {@code HgRepositoryException} with kind {@code CONFIG}.
 * @apiNote Keys that name external commands (for example {@code ui.ssh} or {@code upload-command}) are
 *     never acted on, because the library does not run external programs. This view is not filtered, so it still returns
 *     the text configured for such a key; opening a repository where one is set emits a {@code WARNING} event.
 * @apiNote The view is valid only while the owning {@code Hg} handle is open.
 */
public interface HgConfig {

    /**
     * Returns the raw value text.
     *
     * @param section section name
     * @param name key within the section
     * @return the value exactly as configured, or {@code null} if it is not set
     */
    @Nullable String get(String section, String name);

    /**
     * Returns a boolean value, using the Mercurial spelling rules for true and false.
     *
     * @param section section name
     * @param name key within the section
     * @param defaultValue returned when the key is not set
     * @return the parsed value, or {@code defaultValue}
     * @throws HgRepositoryException with kind {@code CONFIG} if the value is not a boolean
     */
    boolean getBoolean(String section, String name, boolean defaultValue) throws HgRepositoryException;

    /**
     * Returns an integer value.
     *
     * @param section section name
     * @param name key within the section
     * @param defaultValue returned when the key is not set
     * @return the parsed value, or {@code defaultValue}
     * @throws HgRepositoryException with kind {@code CONFIG} if the value is not an integer
     */
    long getLong(String section, String name, long defaultValue) throws HgRepositoryException;

    /**
     * Returns a size in bytes; unit suffixes are accepted.
     *
     * @param section section name
     * @param name key within the section
     * @param defaultValue returned when the key is not set
     * @return the parsed size in bytes, or {@code defaultValue}
     * @throws HgRepositoryException with kind {@code CONFIG} if the value is not a size
     */
    long getByteSize(String section, String name, long defaultValue) throws HgRepositoryException;

    /**
     * Returns a list value, split by Mercurial's comma and whitespace rules.
     *
     * @param section section name
     * @param name key within the section
     * @return the items, or an empty list if the key is not set
     * @throws HgRepositoryException with kind {@code CONFIG} if the value cannot be split
     */
    List<String> getList(String section, String name) throws HgRepositoryException;

    /**
     * Returns the names of sections that have at least one value.
     *
     * @return the section names
     */
    Set<String> sections();
}
