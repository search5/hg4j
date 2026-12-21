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

import org.jspecify.annotations.Nullable;
import java.time.Instant;

/**
 * One signature judgement. Immutable.
 *
 * <p>Each signature packet is one entry (several packets in one line give several entries, in the order inside the
 * line). Judgement uses only the public keys and the judging time that the application gave. Only entries whose
 * status is {@link Status#isValid()} appear in the compatible list that matches Mercurial's {@code sigs} and
 * {@code sigcheck}; the status is always kept distinct so the application can decide (for example, treating
 * expiry as unverified).
 *
 * @apiNote The array values must not be modified by the caller.
 * @param source where it came from
 * @param line line number; 0 for the entry of a censored revision
 * @param targetNode the target node. For a line problem (BAD_LINE, UNKNOWN_VERSION) the text of the node field (an
 *     empty string if missing); otherwise (a judged entry, UNKNOWN_NODE, HIDDEN) the 40 lower-case digits, as in
 *     Mercurial's {@code sigs} output. A line written in upper case is judged by {@code sigs} but not found by
 *     {@code sigcheck}
 * @param targetRevision revision number of the target changeset in this repository; -1 if there is no target or
 *     it is unknown
 * @param status the status
 * @param keyId key id named by the signature (16 upper-case digits), or {@code null} if unknown
 * @param fingerprint fingerprint of the primary key (40 digits; the primary key even if a subkey signed), or
 *     {@code null} if not found
 * @param userId the primary user id (original UTF-8 text; the OpenPGP primary user id if there are several), or
 *     {@code null}. Mercurial's {@code %XX} notation is the CLI's business
 * @param signedAt signing time if present, otherwise {@code null}
 * @param signingText the signed text (41 bytes), or {@code null} if the line state is not {@code OK}
 * @param signature signature bytes (the bytes of the whole line, not of the packet); an empty array if the line is
 *     not {@code OK}
 */
public record SignatureEntry(Source source, int line, String targetNode, long targetRevision, Status status,
                             @Nullable String keyId, @Nullable String fingerprint, @Nullable String userId,
                             @Nullable Instant signedAt, byte @Nullable [] signingText, byte[] signature) {

    /**
     * Origin: one filelog head revision of {@code .hgsigs}, or {@code .hg/localsigs}.
     *
     * @param kind the file kind
     * @param filelogNode12 first 12 digits of the filelog node of {@code .hgsigs}; {@code null} for
     *     {@code LOCALSIGS}
     */
    public record Source(SigFileKind kind, @Nullable String filelogNode12) {}

    /** Status of an entry. The first seven are signature judgements; the others are line and revision problems. */
    public enum Status {
        /** Matches with no problem. Valid. */
        GOOD(true),
        /** Matches, but the signature's expiry time is before the judging time. Valid, but worth reporting. */
        SIG_EXPIRED(true),
        /** Matches, but the signing key (primary or subkey) had expired at the judging time. Valid, but worth reporting. */
        KEY_EXPIRED(true),
        /** Matches, but the signing key or the primary key is revoked. Revocation takes priority over expiry. */
        REVOKED(false),
        /** The key is known but the signature does not match the text. */
        BAD(false),
        /** The signing key is not in the key list (only the key id is reported). */
        UNKNOWN_KEY(false),
        /** The algorithm, digest (such as MD5) or packet version cannot be used. */
        UNSUPPORTED(false),
        /** A malformed line (too few fields, node field format, base64, too long a line, no signature). */
        BAD_LINE(false),
        /** Unknown version. */
        UNKNOWN_VERSION(false),
        /** The node is not in the repository. */
        UNKNOWN_NODE(false),
        /** The node is hidden and the handle's scope does not include hidden changesets (with {@code hg.includingSecretAndHidden()} such a line is judged like any other). */
        HIDDEN(false),
        /** The {@code .hgsigs} revision read was censored. */
        CENSORED(false),
        /**
         * The content of the {@code .hgsigs} revision read cannot be read (stored with LFS but the object is
         * missing or damaged, or the revision is damaged). That revision is one entry with line number 0, and
         * other revisions and {@code localsigs} are read normally, so one revision does not block all
         * signature reading. An I/O error is an exception, not this status.
         */
        UNREADABLE(false);

        private final boolean valid;

        Status(boolean valid) {
            this.valid = valid;
        }

        /**
         * Tells whether Mercurial counts this status as valid.
         *
         * @return {@code true} for {@code GOOD}, {@code SIG_EXPIRED} and {@code KEY_EXPIRED}
         */
        public boolean isValid() {
            return valid;
        }
    }
}
