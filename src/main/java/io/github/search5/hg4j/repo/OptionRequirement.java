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

/**
 * Which value of another option makes this option meaningful. For example, {@code dotencode} is meaningful only if
 * {@code fncache} is {@code true}. A screen can use it to draw linked disabling (turning {@code store} off
 * disables {@code fncache}, {@code dotencode} and {@code share-safe}).
 *
 * @param optionId {@link OptionDescriptor#id()} of the other option
 * @param requiredValue the required value in text form ({@code true}, {@code zstd} and so on)
 */
public record OptionRequirement(String optionId, String requiredValue) {}
