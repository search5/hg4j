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
 * Description of one option for creating a repository. A "new repository" screen can build its input fields from
 * this list.
 *
 * @apiNote The library supplies only the {@code id}; the texts shown on screen (name, description) are chosen by the
 *     application.
 * @param id stable identifier (for example {@code format.usestore}); use it as the key of screen text
 * @param hgKey the Mercurial configuration key
 * @param group format table or server table
 * @param valueType type of the value
 * @param allowedValues values that can be chosen when the type is {@code ENUM}; otherwise empty
 * @param defaultValue text form of the default, or {@code null} if there is none
 * @param support support state
 * @param requires values of other options that this option needs in order to have meaning (all must hold); empty
 *     if none
 * @param summaryKey key of the text that describes the effect (for example a change in requires), or {@code null}
 */
public record OptionDescriptor(String id, String hgKey, OptionGroup group, OptionValueType valueType,
                               List<String> allowedValues, @Nullable String defaultValue, OptionSupport support,
                               List<OptionRequirement> requires, @Nullable String summaryKey) {}
