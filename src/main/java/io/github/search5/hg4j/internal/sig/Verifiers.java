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
import java.util.Arrays;
import org.bouncycastle.asn1.edec.EdECObjectIdentifiers;
import org.bouncycastle.bcpg.EdDSAPublicBCPGKey;
import org.bouncycastle.bcpg.HashAlgorithmTags;
import org.bouncycastle.bcpg.PublicKeyAlgorithmTags;
import org.bouncycastle.crypto.Digest;
import org.bouncycastle.crypto.digests.RIPEMD160Digest;
import org.bouncycastle.crypto.digests.SHA1Digest;
import org.bouncycastle.crypto.digests.SHA224Digest;
import org.bouncycastle.crypto.digests.SHA256Digest;
import org.bouncycastle.crypto.digests.SHA384Digest;
import org.bouncycastle.crypto.digests.SHA512Digest;
import org.bouncycastle.crypto.io.DigestOutputStream;
import org.bouncycastle.crypto.params.Ed448PublicKeyParameters;
import org.bouncycastle.crypto.signers.Ed448Signer;
import org.bouncycastle.openpgp.PGPException;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.bouncycastle.openpgp.operator.PGPContentVerifier;
import org.bouncycastle.openpgp.operator.PGPContentVerifierBuilder;
import org.bouncycastle.openpgp.operator.PGPContentVerifierBuilderProvider;
import org.bouncycastle.openpgp.operator.bc.BcPGPContentVerifierBuilderProvider;

/**
 * Signature verifier provider. It delegates to the library's default provider except for Ed448 keys (algorithm 22), which are
 * verified here.
 *
 * @implNote The library treats an Ed448 point that starts with {@code 0x40} as carrying an Ed25519-style prefix and drops one
 *     byte. GnuPG writes the Ed448 point as 57 bytes without a prefix, so when its first byte happens to be {@code 0x40} the
 *     library rejects a valid signature. Here the first byte is dropped only when the point is 58 bytes long and starts with
 *     {@code 0x40}.
 */
final class Verifiers implements PGPContentVerifierBuilderProvider {
    private static final BcPGPContentVerifierBuilderProvider DELEGATE = new BcPGPContentVerifierBuilderProvider();
    private static final int ED448_POINT = 57;

    @Override
    public PGPContentVerifierBuilder get(int keyAlgorithm, int hashAlgorithm) throws PGPException {
        PGPContentVerifierBuilder base = DELEGATE.get(keyAlgorithm, hashAlgorithm);
        if (keyAlgorithm != PublicKeyAlgorithmTags.EDDSA_LEGACY) {
            return base;
        }
        return pub -> isEd448(pub) ? new Ed448Verifier(pub, hashAlgorithm) : base.build(pub);
    }

    private static boolean isEd448(PGPPublicKey pub) {
        return pub.getAlgorithm() == PublicKeyAlgorithmTags.EDDSA_LEGACY
                && pub.getPublicKeyPacket().getKey() instanceof EdDSAPublicBCPGKey k && k.getCurveOID().equals(EdECObjectIdentifiers.id_Ed448);
    }

    private static Digest digest(int hash) throws PGPException {
        return switch (hash) {
            case HashAlgorithmTags.SHA1 -> new SHA1Digest();
            case HashAlgorithmTags.RIPEMD160 -> new RIPEMD160Digest();
            case HashAlgorithmTags.SHA224 -> new SHA224Digest();
            case HashAlgorithmTags.SHA256 -> new SHA256Digest();
            case HashAlgorithmTags.SHA384 -> new SHA384Digest();
            case HashAlgorithmTags.SHA512 -> new SHA512Digest();
            default -> throw new PGPException("unsupported hash algorithm " + hash);
        };
    }

    /** Hashes the data and verifies an Ed448 signature (empty context) over the digest value. */
    private static final class Ed448Verifier implements PGPContentVerifier {
        private final PGPPublicKey pub;
        private final int hashAlgorithm;
        private final Digest digest;
        private final Ed448PublicKeyParameters point;

        Ed448Verifier(PGPPublicKey pub, int hashAlgorithm) throws PGPException {
            this.pub = pub;
            this.hashAlgorithm = hashAlgorithm;
            this.digest = digest(hashAlgorithm);
            byte[] raw = org.bouncycastle.util.BigIntegers.asUnsignedByteArray(((EdDSAPublicBCPGKey) pub.getPublicKeyPacket().getKey())
                    .getEncodedPoint());
            if (raw.length == ED448_POINT + 1 && raw[0] == 0x40) {
                raw = Arrays.copyOfRange(raw, 1, raw.length);
            }
            if (raw.length > ED448_POINT) {
                throw new PGPException("malformed Ed448 public key");
            }
            byte[] padded = new byte[ED448_POINT];
            System.arraycopy(raw, 0, padded, ED448_POINT - raw.length, raw.length);
            this.point = new Ed448PublicKeyParameters(padded, 0);
        }

        @Override
        public OutputStream getOutputStream() {
            return new DigestOutputStream(digest);
        }

        @Override
        public int getHashAlgorithm() {
            return hashAlgorithm;
        }

        @Override
        public int getKeyAlgorithm() {
            return PublicKeyAlgorithmTags.EDDSA_LEGACY;
        }

        @Override
        public long getKeyID() {
            return pub.getKeyID();
        }

        @Override
        public boolean verify(byte[] expected) {
            byte[] hash = new byte[digest.getDigestSize()];
            digest.doFinal(hash, 0);
            Ed448Signer signer = new Ed448Signer(new byte[0]);
            signer.init(false, point);
            signer.update(hash, 0, hash.length);
            return signer.verifySignature(expected);
        }
    }
}
