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
package io.github.search5.hg4j.model;

/**
 * Kind of a large file object. The shape of the object name differs: LFS uses 64 lower-case hex digits of a
 * SHA-256, a largefile uses the 40 digits of a SHA-1.
 */
public enum ObjectKind {
    /** LFS object (oid is the SHA-256). */
    LFS,
    /** largefiles object (the hash is the SHA-1). */
    LARGEFILE
}
