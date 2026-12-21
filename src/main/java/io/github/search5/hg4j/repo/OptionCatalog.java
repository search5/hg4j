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
package io.github.search5.hg4j.repo;

import org.jspecify.annotations.Nullable;
import java.util.List;

/**
 * Static immutable list of the repository format options and the server feature options, as data. Every row is
 * present: an {@code UNSUPPORTED} option is shown as disabled and a {@code FIXED} one is not a choice. The fields
 * of {@link RepositoryFormat} and {@link ServerFeatures} correspond to {@link OptionDescriptor#id()}.
 *
 * @apiNote Immutable and thread safe.
 */
public abstract class OptionCatalog {

    /** Restricts subclassing to this library. */
    OptionCatalog() {}

    /**
     * Returns all options.
     *
     * @return the options in table order
     */
    public static List<OptionDescriptor> all() {
        return OptionCatalogImpl.ALL;
    }

    /**
     * Returns the options of one table.
     *
     * @param group the table
     * @return the options of that group, in table order
     */
    public static List<OptionDescriptor> of(OptionGroup group) {
        return OptionCatalogImpl.ALL.stream().filter(d -> d.group() == group).toList();
    }

    /**
     * Finds an option by id.
     *
     * @param id the id
     * @return the option, or {@code null} if there is none
     */
    public static @Nullable OptionDescriptor find(String id) {
        return OptionCatalogImpl.ALL.stream().filter(d -> d.id().equals(id)).findFirst().orElse(null);
    }
}
