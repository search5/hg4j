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
 * Kind of signature file. The two kinds differ in how lines are split and numbered.
 */
public enum SigFileKind {
    /** The tracked file {@code .hgsigs}: lines end with {@code \n} or {@code \r\n}, and empty lines are skipped and <b>not counted in line numbers</b>. */
    HGSIGS,
    /** The local file {@code .hg/localsigs}: a trailing {@code \r} does not affect the signature, and line numbers <b>count every line</b>. */
    LOCALSIGS
}
