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

import java.nio.file.Files;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.Vectors;

/** S12 V 절의 구현 시험 항목(정답 없음): 깨진 키, 폐기와 만료가 함께인 키, 여러 스레드. */
class SigVerifierRulesTest {
    private static Map<?, ?> verifyCase(String id) throws Exception {
        for (Object o : (List<?>) ((Map<?, ?>) Vectors.json("S12", "verify.json.xz")).get("cases")) {
            if (id.equals(((Map<?, ?>) o).get("id"))) {
                return (Map<?, ?>) o;
            }
        }
        throw new IllegalStateException(id);
    }

    private static byte[] key(String name) throws Exception {
        return Files.readAllBytes(Vectors.dir().resolve("S12").resolve("keys").resolve(name + ".asc"));
    }

    @Test
    void brokenKeyIsDroppedWithWarningAndOthersContinue() throws Exception {
        Map<?, ?> c = verifyCase("algo-ed25519");
        List<String> warnings = new ArrayList<>();
        byte[] truncated = key("rsa3072");
        truncated = java.util.Arrays.copyOf(truncated, truncated.length / 2);
        PublicKeys keys = PublicKeys.load(List.of(new byte[] {1, 2, 3}, truncated, key("ed25519")), warnings::add);
        List<SigResult> r = SigVerifier.verify(keys, Base64.getDecoder().decode((String) c.get("sig")),
                HexFormat.of().parseHex((String) c.get("data")), Instant.ofEpochSecond(1780272000));
        assertThat(r).extracting(SigResult::status).containsExactly(SigStatus.GOOD);
        assertThat(warnings).isNotEmpty();
    }

    @Test
    void revokedAndExpiredKeyIsRevoked() throws Exception {
        Map<?, ?> c = verifyCase("revoked-revexp");
        PublicKeys keys = PublicKeys.load(List.of(key("revexp")), w -> { });
        List<SigResult> r = SigVerifier.verify(keys, Base64.getDecoder().decode((String) c.get("sig")),
                HexFormat.of().parseHex((String) c.get("data")), Instant.ofEpochSecond(((Number) c.get("now")).longValue()));
        assertThat(r).extracting(SigResult::status).containsExactly(SigStatus.REVOKED);
    }

    @Test
    void emptyKeyListGivesUnknownKey() throws Exception {
        Map<?, ?> c = verifyCase("algo-ed25519");
        PublicKeys keys = PublicKeys.load(List.of(), w -> { });
        List<SigResult> r = SigVerifier.verify(keys, Base64.getDecoder().decode((String) c.get("sig")),
                HexFormat.of().parseHex((String) c.get("data")), Instant.ofEpochSecond(1780272000));
        assertThat(r).extracting(SigResult::status).containsExactly(SigStatus.UNKNOWNKEY);
        assertThat(r.get(0).keyId()).isEqualTo("1FA742C9ED96B2CA");
    }

    // S12 M-6: 같은 공개키 목록을 여러 스레드가 함께 쓴다
    @Test
    void keysCanBeSharedAcrossThreads() throws Exception {
        Map<?, ?> c = verifyCase("keyring-many");
        PublicKeys keys = VerifyVectorTest.keys((List<?>) c.get("keys"), new ArrayList<>());
        byte[] sig = Base64.getDecoder().decode((String) c.get("sig"));
        byte[] data = HexFormat.of().parseHex((String) c.get("data"));
        List<Thread> threads = new ArrayList<>();
        List<Throwable> failures = java.util.Collections.synchronizedList(new ArrayList<>());
        for (int i = 0; i < 6; i++) {
            Thread t = new Thread(() -> {
                try {
                    for (int n = 0; n < 40; n++) {
                        assertThat(SigVerifier.verify(keys, sig, data, Instant.ofEpochSecond(1780272000)))
                                .extracting(SigResult::status).containsExactly(SigStatus.GOOD);
                    }
                } catch (Throwable e) {
                    failures.add(e);
                }
            });
            threads.add(t);
            t.start();
        }
        for (Thread t : threads) {
            t.join();
        }
        assertThat(failures).isEmpty();
    }

    @Test
    void hugeFalseLengthsDoNotAllocate() {
        // 새 형식 packet 머리에 4GiB 길이를 주장하는 쓰레기: 서명 0개, 예외 없음
        byte[] garbage = {(byte) 0xC2, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 4, 0, 0};
        PublicKeys keys = PublicKeys.load(List.of(), w -> { });
        assertThat(SigVerifier.verify(keys, garbage, new byte[41], Instant.EPOCH)).isEmpty();
    }

    @Test
    void compressedPacketBombIsNeverInflated() {
        // 풀면 수십 MiB 가 되는 압축 packet(tag 8)이 든 줄: 풀지 않으므로 서명 0개이고 힙을 쓰지 않는다(V-9a)
        java.io.ByteArrayOutputStream z = new java.io.ByteArrayOutputStream();
        java.util.zip.Deflater d = new java.util.zip.Deflater(9, true);
        byte[] zeros = new byte[1 << 20];
        byte[] buf = new byte[1 << 16];
        for (int i = 0; i < 40; i++) {
            d.setInput(zeros);
            while (!d.needsInput()) {
                int n = d.deflate(buf, 0, buf.length, java.util.zip.Deflater.NO_FLUSH);
                z.write(buf, 0, n);
            }
        }
        d.finish();
        while (!d.finished()) {
            int n = d.deflate(buf);
            z.write(buf, 0, n);
        }
        d.end();
        byte[] body = z.toByteArray();
        assertThat(body.length).isLessThan(48 * 1024);
        byte[] packet = new byte[body.length + 1 + 3];
        packet[0] = (byte) 0xC8; // 새 형식, tag 8
        int len = body.length + 1;
        packet[1] = (byte) (((len - 192) >> 8) + 192);
        packet[2] = (byte) ((len - 192) & 0xff);
        packet[3] = 1; // ZIP
        System.arraycopy(body, 0, packet, 4, body.length);
        PublicKeys keys = PublicKeys.load(List.of(), w -> { });
        assertThat(SigVerifier.verify(keys, packet, new byte[41], Instant.EPOCH)).isEmpty();
    }
}
