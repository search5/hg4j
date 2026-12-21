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
 * Input that names one large file object, accepted by {@code FetchObjectsCommand.setObjects}. Immutable.
 *
 * @apiNote The name is not used in a path or URL before its format has been checked. A wrongly formed name is
 *     rejected by {@code call()} with {@code HgRejectedException} of kind {@code USAGE}.
 * @param kind kind of object
 * @param id for LFS the oid (64 lower-case hex digits), for a largefile the hash (40 hex digits)
 */
public record ObjectRef(ObjectKind kind, String id) {}
