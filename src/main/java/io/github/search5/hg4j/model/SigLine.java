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

/**
 * One parsed line of a signature file. Immutable.
 *
 * <p>The library does <b>not judge</b> the signature: the application passes {@link #signingText} and
 * {@link #signature} to its own verifier (BouncyCastle or similar). Whether the node exists in the repository or
 * is hidden is not checked either; the application asks separately. A line with several signature packets is still
 * one byte array, and splitting it is part of judging.
 *
 * @apiNote A malformed line is marked only in its own entry through {@link #state}; the other lines are read
 *     normally. The array values must not be modified by the caller (they are not copied).
 * @param line line number, 1-based (rules in {@link SigFileKind}); 0 for the entry of a censored revision
 * @param nodeField the node field text (the first field, split only at the first two spaces); an empty string
 *     if the field is missing
 * @param versionField the version field text; an empty string if the field is missing
 * @param signature signature bytes (the third field decoded from base64); an empty array if the line is not
 *     {@code OK}
 * @param signingText the text that was signed: when the node field is 40 hex digits, the 40 lower-case digits
 *     followed by {@code \n} (41 bytes); otherwise {@code null}
 * @param state state of the line
 */
public record SigLine(int line, String nodeField, String versionField, byte[] signature, byte @Nullable [] signingText, State state) {

    /** State of a line. */
    public enum State {
        /** Well formed. Bytes that are not a signature packet are still an {@code OK} entry; judging that is left to verification. */
        OK,
        /** Fewer than three fields. */
        TOO_FEW_FIELDS,
        /** The node field is not 40 hex digits. */
        BAD_NODE_FIELD,
        /** Base64 error (wrong length or padding). */
        BAD_BASE64,
        /** The line exceeds 64 KiB; the whole line is not loaded into memory. */
        TOO_LONG,
        /** The decoded bytes are empty (no signature). */
        EMPTY_SIGNATURE,
        /** The version field is not {@code 0} (including a double space between fields). */
        UNKNOWN_VERSION,
        /** The {@code .hgsigs} of the revision read was censored. It yields no signature and is reported as a single entry with line number 0. */
        CENSORED
    }
}
