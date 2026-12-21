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

import java.util.Date;
import java.util.List;
import org.bouncycastle.openpgp.PGPKeyPair;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.bouncycastle.openpgp.PGPPublicKeyRing;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.PGPSignatureGenerator;
import org.bouncycastle.openpgp.PGPSignatureSubpacketGenerator;
import org.junit.jupiter.api.Test;

/** The revocation of a user id applies only to the bytes of that user id: it does not also discard the expiry of another user id whose text becomes identical through replacement characters. */
class RevokedNonUtf8UidTest {
    @Test
    @SuppressWarnings("deprecation")
    void revokingOneUserIdKeepsAnotherThatDecodesToTheSameText() throws Exception {
        PGPKeyPair kp = KeyForge.pair();
        byte[] revoked = {'t', (byte) 0xff};
        byte[] kept = {'t', (byte) 0xfe};
        PGPPublicKey pub = certify(kp, kp.getPublicKey(), revoked, PGPSignature.POSITIVE_CERTIFICATION, KeyForge.CREATED, 0);
        pub = certify(kp, pub, revoked, PGPSignature.CERTIFICATION_REVOCATION, new Date(KeyForge.CREATED.getTime() + 1000), 0);
        pub = certify(kp, pub, kept, PGPSignature.POSITIVE_CERTIFICATION, KeyForge.CREATED, 3600);
        PGPSignatureGenerator direct = new PGPSignatureGenerator(KeyForge.signer());
        direct.init(PGPSignature.DIRECT_KEY, kp.getPrivateKey());
        PGPSignatureSubpacketGenerator later = new PGPSignatureSubpacketGenerator();
        later.setSignatureCreationTime(false, new Date(KeyForge.CREATED.getTime() + 2000));
        direct.setHashedSubpackets(later.generate());
        pub = PGPPublicKey.addCertification(pub, direct.generateCertification(kp.getPublicKey()));

        PublicKeys keys = PublicKeys.load(List.of(new PGPPublicKeyRing(List.of(pub)).getEncoded()), w -> { });

        assertThat(keys.find(pub.getKeyID())).singleElement()
                .satisfies(k -> assertThat(k.expires()).isEqualTo(KeyForge.CREATED.toInstant().plusSeconds(3600)
                        .truncatedTo(java.time.temporal.ChronoUnit.SECONDS)));
    }

    @SuppressWarnings("deprecation")
    private static PGPPublicKey certify(PGPKeyPair kp, PGPPublicKey pub, byte[] uid, int type, Date when, long expires) throws Exception {
        PGPSignatureSubpacketGenerator hashed = new PGPSignatureSubpacketGenerator();
        hashed.setSignatureCreationTime(false, when);
        if (expires > 0) {
            hashed.setKeyExpirationTime(false, expires);
        }
        PGPSignatureGenerator g = new PGPSignatureGenerator(KeyForge.signer());
        g.init(type, kp.getPrivateKey());
        g.setHashedSubpackets(hashed.generate());
        // the certification of the byte user id is hashed directly (version 4: 0x99 with the key body, 0xB4 with the user id)
        byte[] body = kp.getPublicKey().getPublicKeyPacket().getEncodedContents();
        g.update(java.nio.ByteBuffer.allocate(3).put((byte) 0x99).putShort((short) body.length).array());
        g.update(body);
        g.update(java.nio.ByteBuffer.allocate(5).put((byte) 0xB4).putInt(uid.length).array());
        g.update(uid);
        return PGPPublicKey.addCertification(pub, uid, g.generate());
    }
}
