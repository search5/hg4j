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
/**
 * Commit signing support: {@code .hgsigs} and {@code localsigs} line parsing, OpenPGP signature verification (BouncyCastle),
 * reading signatures from the filelog heads, and signing commits. Internal; not part of the public API.
 */
package io.github.search5.hg4j.internal.sig;
