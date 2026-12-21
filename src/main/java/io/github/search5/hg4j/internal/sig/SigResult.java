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
package io.github.search5.hg4j.internal.sig;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * Verdict for one signature packet.
 *
 * @param status outcome of the check
 * @param keyId issuer key id stated by the signature (16 upper-case hex digits), or {@code null} if it states none
 * @param fingerprint primary key fingerprint (40 upper-case hex digits) if the key was found, otherwise {@code null}
 * @param userId user id of the key, if known
 * @param signedAt signature creation time, if the packet carries one
 */
public record SigResult(SigStatus status, @Nullable String keyId, @Nullable String fingerprint, @Nullable String userId,
        @Nullable Instant signedAt) {}
