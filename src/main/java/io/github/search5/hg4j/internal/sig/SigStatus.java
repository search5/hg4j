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

/** Verdict states for one signature. {@link #valid()} tells which states count as valid. */
public enum SigStatus {
    /** The signature verifies and the key is usable. */
    GOOD(true),
    /** The signature verifies but has expired; still counted as valid. */
    SIGEXPIRED(true),
    /** The signature verifies but the signing key has expired; still counted as valid. */
    KEYEXPIRED(true),
    /** The signing key was revoked. */
    REVOKED(false),
    /** The cryptographic check failed or the packet is malformed. */
    BAD(false),
    /** The issuing key is not in the keyring. */
    UNKNOWNKEY(false),
    /** The signature version or algorithm is not supported. */
    UNSUPPORTED(false);

    private final boolean valid;

    SigStatus(boolean valid) {
        this.valid = valid;
    }

    /**
     * Tells whether this state is listed as valid, as Mercurial does.
     *
     * @return {@code true} for {@link #GOOD}, {@link #SIGEXPIRED} and {@link #KEYEXPIRED}
     */
    public boolean valid() {
        return valid;
    }
}
