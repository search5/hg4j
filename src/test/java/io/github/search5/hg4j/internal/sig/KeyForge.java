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

import java.io.ByteArrayOutputStream;
import java.security.SecureRandom;
import java.util.Date;
import org.bouncycastle.bcpg.BCPGOutputStream;
import org.bouncycastle.bcpg.HashAlgorithmTags;
import org.bouncycastle.bcpg.PublicKeyAlgorithmTags;
import org.bouncycastle.bcpg.sig.KeyFlags;
import org.bouncycastle.crypto.AsymmetricCipherKeyPair;
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator;
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters;
import org.bouncycastle.openpgp.PGPKeyPair;
import org.bouncycastle.openpgp.PGPKeyRingGenerator;
import org.bouncycastle.openpgp.PGPPrivateKey;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.bouncycastle.openpgp.PGPPublicKeyRing;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.PGPSignatureGenerator;
import org.bouncycastle.openpgp.PGPSignatureSubpacketGenerator;
import org.bouncycastle.openpgp.operator.bc.BcPGPContentSignerBuilder;
import org.bouncycastle.openpgp.operator.bc.BcPGPDigestCalculatorProvider;
import org.bouncycastle.openpgp.operator.bc.BcPGPKeyPair;

/** 시험용 공개키 위조 도구(BouncyCastle): 일부러 결함을 넣은 키 고리와 임의 종류의 서명을 만든다. 정답은 실제 gpg 와 hg 가 낸다. */
@SuppressWarnings("deprecation") // 시험 도구: 옛 생성자는 판 3, 4 서명을 만드는 데 충분하다
final class KeyForge {
    private KeyForge() {}

    static final Date CREATED = new Date(System.currentTimeMillis() - 86_400_000L * 30);
    private static final SecureRandom RNG = new SecureRandom();

    static PGPKeyPair pair() throws Exception {
        Ed25519KeyPairGenerator g = new Ed25519KeyPairGenerator();
        g.init(new Ed25519KeyGenerationParameters(RNG));
        AsymmetricCipherKeyPair kp = g.generateKeyPair();
        return new BcPGPKeyPair(PublicKeyAlgorithmTags.EDDSA_LEGACY, kp, CREATED);
    }

    static BcPGPContentSignerBuilder signer() {
        return new BcPGPContentSignerBuilder(PublicKeyAlgorithmTags.EDDSA_LEGACY, HashAlgorithmTags.SHA256);
    }

    enum Sub {
        NONE, WITH_BACKSIG, NO_BACKSIG, BAD_BACKSIG, NO_SIGN_FLAG
    }

    /** 만든 것: 공개키 바이트와 서명에 쓸 개인 키(하위 키가 있으면 하위 키), 주 키. */
    record Forged(byte[] pub, PGPPrivateKey signing, PGPKeyPair master, PGPKeyPair sub, PGPKeyRingGenerator gen) {
        String masterFingerprint() {
            return java.util.HexFormat.of().withUpperCase().formatHex(master.getPublicKey().getFingerprint());
        }
    }

    static Forged ring(String uid, Sub mode) throws Exception {
        PGPKeyPair master = pair();
        PGPSignatureSubpacketGenerator selfFlags = new PGPSignatureSubpacketGenerator();
        selfFlags.setKeyFlags(false, KeyFlags.CERTIFY_OTHER | KeyFlags.SIGN_DATA);
        PGPKeyRingGenerator g = new PGPKeyRingGenerator(PGPSignature.POSITIVE_CERTIFICATION, master, uid,
                new BcPGPDigestCalculatorProvider().get(HashAlgorithmTags.SHA1), selfFlags.generate(), null, signer(), null);
        PGPKeyPair sub = null;
        if (mode != Sub.NONE) {
            sub = pair();
            PGPSignatureSubpacketGenerator hashed = new PGPSignatureSubpacketGenerator();
            hashed.setKeyFlags(false, mode == Sub.NO_SIGN_FLAG ? KeyFlags.ENCRYPT_COMMS : KeyFlags.SIGN_DATA);
            if (mode == Sub.WITH_BACKSIG || mode == Sub.BAD_BACKSIG) {
                PGPKeyPair backBy = mode == Sub.WITH_BACKSIG ? sub : pair();
                PGPSignatureGenerator back = new PGPSignatureGenerator(signer());
                back.init(PGPSignature.PRIMARYKEY_BINDING, backBy.getPrivateKey());
                hashed.addEmbeddedSignature(false, back.generateCertification(master.getPublicKey(), sub.getPublicKey()));
            }
            g.addSubKey(sub, hashed.generate(), null);
        }
        PGPPublicKeyRing ring = g.generatePublicKeyRing();
        return new Forged(ring.getEncoded(), sub != null ? sub.getPrivateKey() : master.getPrivateKey(), master, sub, g);
    }

    /** 임의 종류의 서명 packet 바이트(분리 서명 모양). */
    static byte[] sign(PGPPrivateKey key, int type, byte[] text) throws Exception {
        PGPSignatureGenerator g = new PGPSignatureGenerator(signer());
        g.init(type, key);
        g.update(text);
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        g.generate().encode(o);
        return o.toByteArray();
    }

    /** RFC 9580 의 새 알고리즘(27 번 Ed25519)을 쓰는 키: version 4 또는 6. 자체 서명(user id 인증과 직접 키)을 달아 고리로 만든다. */
    static Forged nativeEd25519(int keyVersion, String uid) throws Exception {
        PGPKeyPair kp = new org.bouncycastle.openpgp.operator.bc.BcPGPKeyPairGeneratorProvider().get(keyVersion, CREATED)
                .generateEd25519KeyPair();
        org.bouncycastle.openpgp.operator.bc.BcPGPContentSignerBuilder b = new BcPGPContentSignerBuilder(
                PublicKeyAlgorithmTags.Ed25519, HashAlgorithmTags.SHA512);
        PGPSignatureSubpacketGenerator h = new PGPSignatureSubpacketGenerator();
        h.setKeyFlags(false, KeyFlags.CERTIFY_OTHER | KeyFlags.SIGN_DATA);
        PGPSignatureGenerator g = new PGPSignatureGenerator(b, kp.getPublicKey());
        g.init(PGPSignature.POSITIVE_CERTIFICATION, kp.getPrivateKey());
        g.setHashedSubpackets(h.generate());
        PGPPublicKey pub = PGPPublicKey.addCertification(kp.getPublicKey(), uid, g.generateCertification(uid, kp.getPublicKey()));
        PGPSignatureGenerator d = new PGPSignatureGenerator(b, kp.getPublicKey());
        d.init(PGPSignature.DIRECT_KEY, kp.getPrivateKey());
        d.setHashedSubpackets(h.generate());
        pub = PGPPublicKey.addCertification(pub, d.generateCertification(kp.getPublicKey()));
        return new Forged(new PGPPublicKeyRing(java.util.List.of(pub)).getEncoded(), kp.getPrivateKey(), kp, null, null);
    }

    /** {@link #nativeEd25519} 키로 서명(키 판에 맞는 서명 판). */
    static byte[] signNative(Forged f, byte[] text) throws Exception {
        PGPSignatureGenerator g = new PGPSignatureGenerator(
                new BcPGPContentSignerBuilder(PublicKeyAlgorithmTags.Ed25519, HashAlgorithmTags.SHA512), f.master().getPublicKey());
        g.init(PGPSignature.BINARY_DOCUMENT, f.signing());
        g.update(text);
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        g.generate().encode(o);
        return o.toByteArray();
    }

    /** 공개키 packet 과 user id 만(자체 서명 없음). */
    static byte[] bareKeyWithUid(PGPKeyPair master, String uid) throws Exception {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        BCPGOutputStream b = new BCPGOutputStream(o);
        b.writePacket(master.getPublicKey().getPublicKeyPacket());
        b.writePacket(new org.bouncycastle.bcpg.UserIDPacket(uid));
        b.close();
        return o.toByteArray();
    }

    static byte[] withExtraCert(PGPPublicKeyRing ring, PGPPublicKey replaced) throws Exception {
        return PGPPublicKeyRing.insertPublicKey(ring, replaced).getEncoded();
    }
}
