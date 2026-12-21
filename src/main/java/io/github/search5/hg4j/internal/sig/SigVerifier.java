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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.bouncycastle.bcpg.BCPGInputStream;
import org.bouncycastle.bcpg.HashAlgorithmTags;
import org.bouncycastle.bcpg.SignatureSubpacket;
import org.bouncycastle.bcpg.SignatureSubpacketTags;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.PGPSignatureSubpacketVector;
import org.bouncycastle.openpgp.operator.PGPContentVerifier;
import org.jspecify.annotations.Nullable;

/**
 * Verifies detached OpenPGP signatures against a set of known public keys.
 *
 * @apiNote Uses neither a server keyring, nor {@code gpg}, nor the network: the keys come only from the {@link PublicKeys}
 *     passed in. One {@link PublicKeys} may be shared by several threads.
 */
public final class SigVerifier {
    private SigVerifier() {}

    private static final Set<Integer> HASHES = Set.of(HashAlgorithmTags.SHA1, HashAlgorithmTags.RIPEMD160,
            HashAlgorithmTags.SHA256, HashAlgorithmTags.SHA384, HashAlgorithmTags.SHA512, HashAlgorithmTags.SHA224);
    /** Accepted public-key algorithms: RSA (1, 3), DSA (17), ECDSA (19), legacy EdDSA (22; Ed448 is told apart by curve OID). The new RFC 9580 numbers (27 Ed25519, 28 Ed448 and so on) are not accepted. */
    private static final Set<Integer> KEY_ALGORITHMS = Set.of(1, 3, 17, 19, 22);
    /**
     * Subpacket types understood even when marked critical (23 types, matching GnuPG 2.4.8). A critical subpacket of any other
     * type (0, 1, 8, 10, 13-15, 17-20, 23, 28, 31, 35, 36, 39-127) makes the signature bad; a non-critical one is skipped
     * whatever its type. Applies to both the hashed and the unhashed area.
     */
    private static final Set<Integer> KNOWN_SUBPACKETS = Set.of(2, 3, 4, 5, 6, 7, 9, 11, 12, 16, 21, 22, 24, 25, 26, 27, 29, 30, 32, 33,
            34, 37, 38);

    /**
     * Verifies every leading signature packet of the signature bytes.
     *
     * @param keys known public keys
     * @param signature raw (binary or armored) signature bytes
     * @param signedText exact bytes that were signed
     * @param now evaluation time for key and signature expiry
     * @return one verdict per signature packet, in order; empty if there is no signature packet
     * @apiNote Malformed or unsupported packets yield {@link SigStatus#UNSUPPORTED} or {@link SigStatus#BAD} entries instead of
     *     exceptions; reading stops at the first damaged packet.
     */
    public static List<SigResult> verify(PublicKeys keys, byte[] signature, byte[] signedText, Instant now) {
        List<SigResult> out = new ArrayList<>();
        for (byte[] packet : OpenPgpPackets.leadingSignaturePackets(signature)) {
            out.add(verifyOne(keys, packet, signedText, now));
        }
        return out;
    }

    private static SigResult verifyOne(PublicKeys keys, byte[] packet, byte[] text, Instant now) {
        PGPSignature sig;
        try {
            sig = new PGPSignature(new BCPGInputStream(new ByteArrayInputStream(packet)));
        } catch (Exception | LinkageError e) {
            return new SigResult(SigStatus.UNSUPPORTED, null, null, null, null);
        }
        long id = issuerId(sig);
        String keyId = id == 0 ? null : String.format("%016X", id);
        Instant signedAt = sig.getCreationTime() == null ? null : sig.getCreationTime().toInstant();
        if (sig.getVersion() != 3 && sig.getVersion() != 4 && sig.getVersion() != 5) {
            return new SigResult(SigStatus.UNSUPPORTED, keyId, null, null, signedAt);
        }
        if (!KEY_ALGORITHMS.contains(sig.getKeyAlgorithm())) {
            return new SigResult(SigStatus.UNSUPPORTED, keyId, null, null, signedAt);
        }
        if (sig.getSignatureType() != PGPSignature.BINARY_DOCUMENT && sig.getSignatureType() != PGPSignature.CANONICAL_TEXT_DOCUMENT
                || !HASHES.contains(sig.getHashAlgorithm())) {
            return new SigResult(SigStatus.UNSUPPORTED, keyId, null, null, signedAt);
        }
        List<PublicKeys.Key> candidates = keys.find(id);
        if (candidates.isEmpty()) {
            return new SigResult(SigStatus.UNKNOWNKEY, keyId, null, null, signedAt);
        }
        PublicKeys.Key matched = null;
        PublicKeys.Key firstSigner = null;
        for (PublicKeys.Key k : candidates) {
            if (!k.canSign()) {
                continue;
            }
            if (firstSigner == null) {
                firstSigner = k;
            }
            if (cryptoOk(sig, k, text)) {
                matched = k;
                break;
            }
        }
        if (firstSigner == null) {
            return new SigResult(SigStatus.UNKNOWNKEY, keyId, null, null, signedAt);
        }
        if (matched == null) {
            return new SigResult(SigStatus.BAD, keyId, firstSigner.fingerprint(), firstSigner.userId(), signedAt);
        }
        SigStatus st = semantic(sig, matched, now);
        return new SigResult(st, keyId, matched.fingerprint(), matched.userId(), signedAt);
    }

    /**
     * Issuer key id stated by the signature. When there is no issuer-key-id subpacket and the issuer-fingerprint subpacket is
     * version 6, the id is unknown and 0 is returned (GnuPG also reports 0; version 6 keys are not in the key list).
     */
    private static long issuerId(PGPSignature sig) {
        long id = sig.getKeyID();
        if (id != 0 && sig.getVersion() >= 5) {
            boolean idPacket = false;
            boolean fprV6 = false;
            for (PGPSignatureSubpacketVector area : new PGPSignatureSubpacketVector[] {sig.getHashedSubPackets(), sig.getUnhashedSubPackets()}) {
                if (area == null) {
                    continue;
                }
                idPacket |= area.getSubpacket(SignatureSubpacketTags.ISSUER_KEY_ID) != null;
                SignatureSubpacket f = area.getSubpacket(SignatureSubpacketTags.ISSUER_FINGERPRINT);
                fprV6 |= f != null && f.getData().length > 0 && f.getData()[0] == 6;
            }
            if (!idPacket && fprV6) {
                return 0;
            }
        }
        return id;
    }

    private static boolean cryptoOk(PGPSignature sig, PublicKeys.Key k, byte[] text) {
        try {
            if (sig.getVersion() <= 4 && k.key().getVersion() == 4) {
                sig.init(PublicKeys.VERIFIERS, k.key());
                sig.update(text);
                return sig.verify();
            }
            return verifyMixed(sig, k.key(), text);
        } catch (Exception | LinkageError e) {
            return false;
        }
    }

    /**
     * Cryptographic check for a version 5 signature or a signature over a version 5 key.
     *
     * @implNote The library's {@code init} rejects mismatched version pairs and cannot build the hashed input of a version 5
     *     document signature (six zero bytes between the signature header and the trailer). The bytes fed to the hash are
     *     therefore assembled here and handed to the library's per-algorithm verifier (RSA, DSA, ECDSA, and EdDSA for Ed25519
     *     and Ed448). Text mode (type {@code 0x01}) feeds the text with line ends converted to CRLF.
     */
    private static boolean verifyMixed(PGPSignature sig, PGPPublicKey pub, byte[] text) throws Exception {
        PGPContentVerifier verifier = PublicKeys.VERIFIERS.get(sig.getKeyAlgorithm(), sig.getHashAlgorithm()).build(pub);
        OutputStream out = verifier.getOutputStream();
        out.write(sig.getSignatureType() == PGPSignature.CANONICAL_TEXT_DOCUMENT ? crlf(text) : text);
        byte[] trailer = sig.getSignatureTrailer();
        if (sig.getVersion() == 5) {
            int headerLen = trailer.length - 10; // the trailer is version (1), 0xFF (1), signature header length (8)
            out.write(trailer, 0, headerLen);
            out.write(new byte[6]);
            out.write(trailer, headerLen, 10);
        } else {
            out.write(trailer);
        }
        out.close();
        return verifier.verify(sig.getSignature());
    }

    private static byte[] crlf(byte[] in) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(in.length + 16);
        for (int i = 0; i < in.length; i++) {
            byte b = in[i];
            if (b == '\r' || b == '\n') {
                if (b == '\r' && i + 1 < in.length && in[i + 1] == '\n') {
                    i++;
                }
                o.write('\r');
                o.write('\n');
            } else {
                o.write(b);
            }
        }
        return o.toByteArray();
    }

    /**
     * Status of a cryptographically valid signature: unknown critical subpacket, signature older than the key, revocation, and
     * expiry, checked in that order.
     *
     * @implNote A signature expires from the second its lifetime ends, whereas a key stays valid through its expiry second;
     *     both match GnuPG.
     */
    private static SigStatus semantic(PGPSignature sig, PublicKeys.Key key, Instant now) {
        for (PGPSignatureSubpacketVector area : new PGPSignatureSubpacketVector[] {sig.getHashedSubPackets(), sig.getUnhashedSubPackets()}) {
            if (area == null) {
                continue;
            }
            for (SignatureSubpacket sp : area.toArray()) {
                if (sp.isCritical() && !KNOWN_SUBPACKETS.contains(sp.getType())) {
                    return SigStatus.BAD;
                }
            }
        }
        Instant signedAt = sig.getCreationTime().toInstant();
        if (signedAt.isBefore(key.created()) || now.getEpochSecond() < key.created().getEpochSecond()) {
            return SigStatus.UNSUPPORTED; // signature dated before key creation, or the key does not exist yet at evaluation time (GnuPG rejects it too)
        }
        if (key.revoked()) {
            return SigStatus.REVOKED;
        }
        PGPSignatureSubpacketVector hashed = sig.getHashedSubPackets();
        if (hashed != null) {
            long life = hashed.getSignatureExpirationTime();
            if (life > 0 && now.getEpochSecond() >= signedAt.getEpochSecond() + life) { // expired from that second on, as in GnuPG
                return SigStatus.SIGEXPIRED;
            }
        }
        @Nullable Instant expires = key.expires();
        if (expires != null && now.getEpochSecond() > expires.getEpochSecond()) { // valid through that second, as in GnuPG
            return SigStatus.KEYEXPIRED;
        }
        return SigStatus.GOOD;
    }
}
