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
 * Kind of archive. Names are case sensitive.
 *
 * @apiNote An unknown kind is rejected with {@code HgRejectedException} of kind {@code USAGE}. Subrepositories
 *     ({@code -S}) are not supported.
 */
public enum ArchiveFormat {
    /** Written as files into a folder (no prefix). */
    FILES,
    /** tar (pax). */
    TAR,
    /** tar with gzip. */
    TGZ,
    /** tar with bzip2. */
    TBZ2,
    /** tar with xz. */
    TXZ,
    /** zip, compressed. */
    ZIP,
    /** zip, stored without compression. It is never chosen from the destination name, only when given explicitly. */
    UZIP
}
