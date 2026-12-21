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
package io.github.search5.hg4j.query;

/**
 * Public or private marker of a tag. A value exists only in a tag query by a handle whose scope is wider than the default.
 */
public enum TagVisibility {
    /** A tag that appears with the same value in the list of the default scope. */
    PUBLIC,
    /** A tag that does not appear with the same value in the default scope list (it is defined only in secret changesets, a secret changeset moved its public value, or its target is secret), or one that is shown only because the scope includes hidden changesets. It does not say which of these applies. */
    PRIVATE
}
