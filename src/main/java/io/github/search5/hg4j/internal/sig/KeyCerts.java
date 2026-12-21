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

import java.io.OutputStream;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.operator.PGPContentVerifier;
import org.jspecify.annotations.Nullable;

/**
 * Cryptographic verification of signatures made over keys: self-certifications, direct-key signatures, revocations, subkey
 * bindings, and cross-certifications.
 *
 * @implNote The key header in the hashed input is chosen by the version of the key, not of the signature: a version 4 key uses
 *     {@code 0x99} and a two-byte length, a version 5 key uses {@code 0x9A} and a four-byte length; a user id uses
 *     {@code 0xB4} and a four-byte length. Mismatched pairs (a version 4 signature over a version 5 key) are accepted, so the
 *     bytes are fed straight to the library's per-algorithm verifier instead of going through the library's {@code init}, which
 *     checks versions. Unlike a document signature, no zero byte is appended after the signature header.
 */
final class KeyCerts {
    private KeyCerts() {}

    /** Tells whether {@code signer} made {@code sig} over {@code first} (and {@code second} and {@code userId}, when given); any failure to check yields {@code false}. */
    static boolean verify(PGPSignature sig, PGPPublicKey signer, PGPPublicKey first, @Nullable PGPPublicKey second,
            byte @Nullable [] userId) {
        try {
            PGPContentVerifier v = PublicKeys.VERIFIERS.get(sig.getKeyAlgorithm(), sig.getHashAlgorithm()).build(signer);
            OutputStream out = v.getOutputStream();
            writeKey(out, first);
            if (second != null) {
                writeKey(out, second);
            }
            if (userId != null) {
                out.write(0xB4);
                writeInt(out, userId.length);
                out.write(userId);
            }
            out.write(sig.getSignatureTrailer());
            out.close();
            return v.verify(sig.getSignature());
        } catch (Exception | LinkageError e) {
            return false;
        }
    }

    private static void writeKey(OutputStream out, PGPPublicKey key) throws java.io.IOException {
        byte[] b = key.getPublicKeyPacket().getEncodedContents();
        if (key.getVersion() == 5) {
            out.write(0x9A);
            writeInt(out, b.length);
        } else {
            out.write(0x99);
            out.write(b.length >> 8);
            out.write(b.length);
        }
        out.write(b);
    }

    private static void writeInt(OutputStream out, int n) throws java.io.IOException {
        out.write(n >>> 24);
        out.write(n >>> 16);
        out.write(n >>> 8);
        out.write(n);
    }
}
