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

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.bouncycastle.bcpg.SignatureSubpacket;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.PGPSignatureGenerator;
import org.bouncycastle.openpgp.PGPSignatureSubpacketGenerator;
import org.junit.jupiter.api.Test;

/**
 * S12 V-11: exactly 23 signature subpacket types are accepted when critical, and any other critical type makes the
 * signature {@code bad} (no distinction between hashed and unhashed areas).
 * For every type 0-127, both areas and both critical settings, one signature is built and its verdict asserted,
 * mirroring the 512 observations made with gpg 2.4.8 in the specification.
 */
@SuppressWarnings("deprecation") // test helper (same as KeyForge)
class SigSubpacketSetTest {
    private static final Set<Integer> UNDERSTOOD = Set.of(2, 3, 4, 5, 6, 7, 9, 11, 12, 16, 21, 22, 24, 25, 26, 27, 29, 30, 32, 33, 34, 37, 38);

    /**
     * Returns a correctly shaped body for each type (one zero byte for unknown types) so that BouncyCastle can read the
     * subpacket.
     */
    private static byte[] body(int type, long now, long keyId) {
        return switch (type) {
            case 2, 3, 9 -> new byte[] {(byte) (now >> 24), (byte) (now >> 16), (byte) (now >> 8), (byte) now};
            case 4, 7, 25, 27, 29 -> new byte[] {1};
            case 5 -> new byte[] {1, 1};
            case 12 -> {
                byte[] b = new byte[22];
                b[0] = (byte) 0x80;
                b[1] = 22;
                yield b;
            }
            case 16 -> java.nio.ByteBuffer.allocate(8).putLong(keyId).array();
            case 20 -> new byte[8];
            case 31 -> new byte[22];
            case 39 -> new byte[] {0, 0};
            case 30 -> new byte[] {1};
            case 33 -> {
                byte[] b = new byte[21];
                b[0] = 4;
                yield b;
            }
            case 6 -> new byte[] {'x', 0};
            case 24, 26 -> "x".getBytes(StandardCharsets.US_ASCII);
            default -> new byte[] {0};
        };
    }

    private static SigStatus verdict(KeyForge.Forged key, int type, boolean critical, boolean hashed) throws Exception {
        byte[] text = "subpacket set".getBytes(StandardCharsets.UTF_8);
        PGPSignatureSubpacketGenerator h = new PGPSignatureSubpacketGenerator();
        PGPSignatureSubpacketGenerator u = new PGPSignatureSubpacketGenerator();
        long now = Instant.now().getEpochSecond();
        SignatureSubpacket sp = new SignatureSubpacket(type, critical, false, body(type, now, key.signing().getKeyID())) { };
        if (hashed) {
            if (type != 2) { // the signer already adds the signature time (2), so avoid a duplicate; type 2 is added by hand below
                h.addCustomSubpacket(sp);
            } else {
                h.setSignatureCreationTime(critical, new java.util.Date(now * 1000));
            }
        } else {
            u.addCustomSubpacket(sp);
        }
        PGPSignatureGenerator g = new PGPSignatureGenerator(KeyForge.signer());
        g.init(PGPSignature.BINARY_DOCUMENT, key.signing());
        g.setHashedSubpackets(h.generate());
        g.setUnhashedSubpackets(u.generate());
        g.update(text);
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        g.generate().encode(o);
        PublicKeys keys = PublicKeys.load(List.of(key.pub()), w -> { });
        List<SigResult> r = SigVerifier.verify(keys, o.toByteArray(), text, Instant.now().plusSeconds(60));
        assertThat(r).hasSize(1);
        return r.get(0).status();
    }

    @Test
    void criticalSubpacketKindsAreUnderstoodForExactlyTheTwentyThreeOfV11() throws Exception {
        KeyForge.Forged key = KeyForge.ring("set <set@example.org>", KeyForge.Sub.NONE);
        List<String> wrong = new ArrayList<>();
        int understoodSeen = 0;
        for (int type = 0; type <= 127; type++) {
            for (boolean hashed : new boolean[] {true, false}) {
                SigStatus plain = verdict(key, type, false, hashed);
                if (plain != SigStatus.GOOD) {
                    wrong.add("종류 " + type + (hashed ? " hashed" : " unhashed") + " critical 아님: " + plain);
                }
                SigStatus crit = verdict(key, type, true, hashed);
                SigStatus want = UNDERSTOOD.contains(type) ? SigStatus.GOOD : SigStatus.BAD;
                if (crit != want) {
                    wrong.add("종류 " + type + (hashed ? " hashed" : " unhashed") + " critical: " + crit + " (기대 " + want + ")");
                }
                if (UNDERSTOOD.contains(type) && crit == SigStatus.GOOD) {
                    understoodSeen++;
                }
            }
        }
        assertThat(wrong).isEmpty();
        assertThat(understoodSeen).as("이해하는 23종 x 두 영역").isEqualTo(46);
        assertThat(UNDERSTOOD).hasSize(23);
    }
}
