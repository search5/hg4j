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

/**
 * Changeset author text: Mercurial's one-line "Name &lt;email&gt;". The timestamp is passed separately as an
 * {@link java.time.OffsetDateTime}.
 *
 * <p>The record keeps the text as given and does not parse it.
 *
 * @apiNote The constructor never throws; the check is done by the writing command's {@code call()}. It trims
 *     leading and trailing ASCII whitespace and rejects the value with {@code HgRejectedException} of kind
 *     {@code USER} if it is empty, contains a newline ({@code \n}) or NUL, or cannot be encoded as UTF-8 (an unpaired
 *     surrogate).
 * @apiNote The text is stored as UTF-8. When reading a changeset whose author is not valid UTF-8, it is
 *     decoded as ISO-8859-1.
 * @apiNote The time part has second resolution plus a time zone offset; sub-second values are dropped.
 * @param text the author text, possibly not yet trimmed
 */
public record HgUser(String text) {}
