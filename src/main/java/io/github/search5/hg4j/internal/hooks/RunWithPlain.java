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
package io.github.search5.hg4j.internal.hooks;

/**
 * Value of {@code <name>:run-with-plain}: whether {@code HGPLAIN} is set for the hook.
 *
 * @implNote As in Mercurial 7.2 (observed), {@link #YES}, the default, sets {@code HGPLAIN=1}; {@link #NO} always sets it to an empty
 *     value even if the server process inherited one; {@link #AUTO} sets {@code 1} when the server process is in plain mode ({@code HGPLAIN} or
 *     {@code HGPLAINEXCEPT} is present in its environment, even with an empty value) and an empty value otherwise.
 */
public enum RunWithPlain {
    /** Set {@code HGPLAIN=1}. */
    YES,
    /** Always set {@code HGPLAIN} to an empty value. */
    NO,
    /** Set {@code HGPLAIN=1} when the server process is in plain mode, otherwise an empty value. */
    AUTO
}
