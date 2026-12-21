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
package io.github.search5.hg4j.internal.lfs;

/** State of an object file: missing, present with a matching SHA-256, or present with a wrong hash. */
public enum ObjectState {
    /** There is no such file. */
    ABSENT,
    /** The file exists and its content hash matches the name. */
    OK,
    /** The file exists but its content hash differs from the name. */
    CORRUPT
}
