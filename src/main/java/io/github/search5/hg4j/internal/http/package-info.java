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
 * The HTTP server transport: parsing of servlet requests (repository address, {@code cmd}, arguments, protocol capabilities),
 * the order of the decisions, the response framing and the compression negotiation. The meaning of the wire commands is handled
 * by {@code internal.wire.WireServer}; this package deals with the transport only. It is internal and not part of the public API.
 */
@org.jspecify.annotations.NullMarked
package io.github.search5.hg4j.internal.http;
