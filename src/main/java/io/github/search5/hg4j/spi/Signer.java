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
package io.github.search5.hg4j.spi;

/**
 * Signing means supplied by the application through {@code SignCommand.setSigner}. It receives the text to sign (the
 * node as 40 lower-case digits plus {@code \n}, 41 bytes) and returns the bytes of an OpenPGP <b>detached
 * signature</b> (binary or armor).
 *
 * @apiNote The library never receives or keeps a secret key or passphrase and never runs an external program; it makes
 *     no difference whether the application uses gpg, an agent, an HSM or BouncyCastle.
 * @apiNote Called once per target, in the given order (twice if the same target is given twice). It is called
 *     <b>without holding the repository lock</b>, since waiting for human input or a remote device is possible, and on
 *     the calling thread.
 * @apiNote If any call fails (an exception, an empty value, or bytes that are not an OpenPGP signature packet),
 *     nothing is written and the command ends with {@code HgRejectedException} of kind {@code SIGNATURE}. The
 *     returned bytes are stored as base64 without modification.
 */
@FunctionalInterface
public interface Signer {

    /**
     * Signs the text.
     *
     * @param signingText the text to sign (41 bytes)
     * @return the bytes of the detached signature
     * @throws Exception if signing fails; the whole command then fails
     */
    byte[] sign(byte[] signingText) throws Exception;
}
