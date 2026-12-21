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
import java.util.List;
import org.bouncycastle.bcpg.SignatureSubpacket;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.PGPSignatureGenerator;
import org.bouncycastle.openpgp.PGPSignatureSubpacketGenerator;
import org.junit.jupiter.api.Test;

/**
 * S12 V-11 gap: a signature with a named notation that has a value (subpacket type 20) is bad when the notation is
 * critical, in either the hashed or the unhashed area, and good when it is not critical.
 */
@SuppressWarnings("deprecation") // test helper (same as KeyForge)
class SigNotationGapTest {
    /**
     * Human-readable notation: 4 flag bytes (0x80), 2-byte name length, 2-byte value length, then the name and the
     * value.
     */
    private static byte[] namedNotation() {
        byte[] name = "owner@example.org".getBytes(StandardCharsets.UTF_8);
        byte[] value = "hg4j".getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes(new byte[] {(byte) 0x80, 0, 0, 0, 0, (byte) name.length, 0, (byte) value.length});
        o.writeBytes(name);
        o.writeBytes(value);
        return o.toByteArray();
    }

    private static SigStatus verdict(KeyForge.Forged key, boolean critical, boolean hashed) throws Exception {
        byte[] text = "named notation".getBytes(StandardCharsets.UTF_8);
        PGPSignatureSubpacketGenerator h = new PGPSignatureSubpacketGenerator();
        PGPSignatureSubpacketGenerator u = new PGPSignatureSubpacketGenerator();
        SignatureSubpacket sp = new SignatureSubpacket(20, critical, false, namedNotation()) { };
        (hashed ? h : u).addCustomSubpacket(sp);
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
    void v11ACriticalNotationWithANameIsRefusedInBothAreasAndANonCriticalOneIsSkipped() throws Exception {
        KeyForge.Forged key = KeyForge.ring("notation <notation@example.org>", KeyForge.Sub.NONE);
        for (boolean hashed : new boolean[] {true, false}) {
            assertThat(verdict(key, true, hashed)).as("critical, " + (hashed ? "hashed" : "unhashed")).isEqualTo(SigStatus.BAD);
            assertThat(verdict(key, false, hashed)).as("non-critical, " + (hashed ? "hashed" : "unhashed")).isEqualTo(SigStatus.GOOD);
        }
    }
}
