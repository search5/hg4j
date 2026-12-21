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
 * Server-side handling of wire protocol commands, independent of the transport (HTTP or SSH). It takes a command name, already
 * parsed arguments and a body stream, and returns the kind of response together with the response bytes, written as a stream.
 * The transport layer only needs to call {@link io.github.search5.hg4j.internal.wire.WireServer}. Not public API.
 */
@org.jspecify.annotations.NullMarked
package io.github.search5.hg4j.internal.wire;
