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

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Date;
import org.bouncycastle.asn1.edec.EdECObjectIdentifiers;
import org.bouncycastle.bcpg.EdDSAPublicBCPGKey;
import org.bouncycastle.bcpg.HashAlgorithmTags;
import org.bouncycastle.bcpg.PublicKeyAlgorithmTags;
import org.bouncycastle.bcpg.PublicKeyPacket;
import org.bouncycastle.crypto.digests.SHA256Digest;
import org.bouncycastle.crypto.params.Ed448PrivateKeyParameters;
import org.bouncycastle.crypto.signers.Ed448Signer;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.bouncycastle.openpgp.operator.PGPContentVerifier;
import org.bouncycastle.openpgp.operator.bc.BcKeyFingerprintCalculator;
import org.junit.jupiter.api.Test;

/**
 * S12 V-6(175절 8604): 알고리즘 22 의 Ed448 점은 접두사 없는 57바이트(gpg)와 {@code 0x40} 접두사를 붙인 58바이트 두 형식을 모두 받는다.
 * gpg 는 58바이트 형식을 만들지 않으므로 키와 서명을 여기서 만든다(정답은 gpg 가 아니라 Ed448 서명 자체의 참거짓이다).
 */
class Ed448PrefixedPointTest {
    @Test
    void aPointWithTheLegacyPrefixVerifiesLikeTheBarePoint() throws Exception {
        Ed448PrivateKeyParameters secret = new Ed448PrivateKeyParameters(new SecureRandom());
        byte[] point = secret.generatePublicKey().getEncoded();
        byte[] prefixed = new byte[point.length + 1];
        prefixed[0] = 0x40;
        System.arraycopy(point, 0, prefixed, 1, point.length);
        byte[] data = "signed text\n".getBytes(StandardCharsets.UTF_8);
        byte[] signature = sign(secret, data);
        byte[] other = "signed text!\n".getBytes(StandardCharsets.UTF_8);
        for (byte[] encoded : new byte[][] {point, prefixed}) {
            assertThat(verify(encoded, data, signature)).as("%d bytes", encoded.length).isTrue();
            assertThat(verify(encoded, other, signature)).as("%d bytes", encoded.length).isFalse();
        }
    }

    private static byte[] sign(Ed448PrivateKeyParameters secret, byte[] data) {
        SHA256Digest digest = new SHA256Digest();
        digest.update(data, 0, data.length);
        byte[] hash = new byte[digest.getDigestSize()];
        digest.doFinal(hash, 0);
        Ed448Signer signer = new Ed448Signer(new byte[0]);
        signer.init(true, secret);
        signer.update(hash, 0, hash.length);
        return signer.generateSignature();
    }

    private static boolean verify(byte[] encodedPoint, byte[] data, byte[] signature) throws Exception {
        EdDSAPublicBCPGKey key = new EdDSAPublicBCPGKey(EdECObjectIdentifiers.id_Ed448, new BigInteger(1, encodedPoint));
        PGPPublicKey pub = new PGPPublicKey(new PublicKeyPacket(4, PublicKeyAlgorithmTags.EDDSA_LEGACY, new Date(0), key),
                new BcKeyFingerprintCalculator());
        PGPContentVerifier verifier = PublicKeys.VERIFIERS.get(PublicKeyAlgorithmTags.EDDSA_LEGACY, HashAlgorithmTags.SHA256).build(pub);
        verifier.getOutputStream().write(data);
        return verifier.verify(signature);
    }
}
