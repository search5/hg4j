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
 * Push reception, independent of the transport: takes the meaning of a request that was already read (for {@code unbundle} the
 * {@code heads} confirmation and the bundle stream, for {@code pushkey} namespace, key, old value and new value), processes it
 * in one transaction and returns the meaning of the response. The transports (HTTP, SSH and the wire command parsing) call
 * {@link io.github.search5.hg4j.internal.push.PushReceiver}. This package is internal and not part of the public API.
 */
@org.jspecify.annotations.NullMarked
package io.github.search5.hg4j.internal.push;
