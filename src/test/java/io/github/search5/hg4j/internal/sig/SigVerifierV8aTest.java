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

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * S12 V-8a: (가) 발행 키 id 를 알 수 없는 서명(판 4 서명에서 발행 키 id 하위 packet 을 지운 것)은 키 id 를 빈 값으로 두고
 * {@code unknownkey}. (나) 서명 종류가 0x00, 0x01 이 아니면 다른 조건(키가 목록에 있고 서명이 유효함)과 관계없이 {@code unsupported}.
 */
class SigVerifierV8aTest {
    private static final byte[] TEXT = "signed text\n".getBytes(StandardCharsets.ISO_8859_1);
    private static final Instant NOW = Instant.now();

    @Test
    void aSignatureTypeOtherThanBinaryOrTextIsUnsupportedEvenWithAKnownKeyAndValidCrypto() throws Exception {
        KeyForge.Forged k = KeyForge.ring("k <k@example.test>", KeyForge.Sub.NONE);
        PublicKeys keys = PublicKeys.load(List.of(k.pub()), w -> { });
        for (int type : new int[] {0x02, 0x10, 0x13, 0x18, 0x1f, 0x20, 0x28, 0x30}) {
            byte[] sig;
            try {
                sig = KeyForge.sign(k.signing(), type, TEXT);
            } catch (Exception cannotForge) {
                continue; // 생성기가 만들기를 거절하는 종류는 거절 쪽이 시험 대상이 아니다
            }
            List<SigResult> r = SigVerifier.verify(keys, sig, TEXT, NOW);
            assertThat(r).as("type 0x%02x", type).extracting(SigResult::status).containsExactly(SigStatus.UNSUPPORTED);
        }
        // 대조: 0x00 은 같은 키와 글로 유효하다
        assertThat(SigVerifier.verify(keys, KeyForge.sign(k.signing(), 0, TEXT), TEXT, NOW)).extracting(SigResult::status)
                .containsExactly(SigStatus.GOOD);
    }

    /** v4 서명 packet 에서 발행 키 id 하위 packet(16)을 지운다(unhashed 영역은 서명 계산에 들지 않는다). */
    private static byte[] withoutIssuerKeyId(byte[] packet) {
        int pos = 0;
        int b0 = packet[pos++] & 0xff;
        int len;
        if ((b0 & 0x40) != 0) { // 새 형식
            int l = packet[pos++] & 0xff;
            if (l < 192) {
                len = l;
            } else {
                len = ((l - 192) << 8) + (packet[pos++] & 0xff) + 192;
            }
        } else { // 옛 형식
            int t = b0 & 3;
            len = 0;
            int n = t == 0 ? 1 : t == 1 ? 2 : 4;
            for (int i = 0; i < n; i++) {
                len = (len << 8) | (packet[pos++] & 0xff);
            }
        }
        byte[] body = java.util.Arrays.copyOfRange(packet, pos, pos + len);
        int hl = ((body[4] & 0xff) << 8) | (body[5] & 0xff);
        int ustart = 6 + hl;
        int ul = ((body[ustart] & 0xff) << 8) | (body[ustart + 1] & 0xff);
        java.io.ByteArrayOutputStream kept = new java.io.ByteArrayOutputStream();
        int q = ustart + 2;
        int end = q + ul;
        while (q < end) {
            int l = body[q] & 0xff;
            int hdr = 1;
            if (l >= 192 && l < 255) {
                l = ((l - 192) << 8) + (body[q + 1] & 0xff) + 192;
                hdr = 2;
            } else if (l == 255) {
                l = ((body[q + 1] & 0xff) << 24) | ((body[q + 2] & 0xff) << 16) | ((body[q + 3] & 0xff) << 8) | (body[q + 4] & 0xff);
                hdr = 5;
            }
            int type = body[q + hdr] & 0x7f;
            if (type != 16) {
                kept.write(body, q, hdr + l);
            }
            q += hdr + l;
        }
        java.io.ByteArrayOutputStream nb = new java.io.ByteArrayOutputStream();
        nb.write(body, 0, ustart);
        nb.write(kept.size() >> 8);
        nb.write(kept.size());
        nb.writeBytes(kept.toByteArray());
        nb.write(body, end, body.length - end);
        byte[] nbody = nb.toByteArray();
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.write(0xC2);
        if (nbody.length < 192) {
            out.write(nbody.length);
        } else {
            int v = nbody.length - 192;
            out.write((v >> 8) + 192);
            out.write(v & 0xff);
        }
        out.writeBytes(nbody);
        return out.toByteArray();
    }

    @Test
    void aSignatureWithoutAnIssuerKeyIdIsUnknownKeyWithAnEmptyKeyId() throws Exception {
        KeyForge.Forged k = KeyForge.ring("k <k@example.test>", KeyForge.Sub.NONE);
        byte[] sig = withoutIssuerKeyId(KeyForge.sign(k.signing(), 0, TEXT));
        PublicKeys keys = PublicKeys.load(List.of(k.pub()), w -> { });
        List<SigResult> r = SigVerifier.verify(keys, sig, TEXT, NOW);
        assertThat(r).hasSize(1);
        assertThat(r.get(0).status()).isEqualTo(SigStatus.UNKNOWNKEY);
        assertThat(r.get(0).keyId()).as("키 id 는 빈 값").isNull();
    }
}
