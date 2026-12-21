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
package io.github.search5.hg4j.internal.remote;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.internal.exchange.Bundle2Writer;
import io.github.search5.hg4j.internal.exchange.ExchangeLimits;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.HgLimits;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** S08 의 원격 응답, 주소 규칙에서 찾은 어긋남(AUD-B2b). */
class AuditWireShapesTest {

    private static byte[] bundle(String partName, Map<String, String> params, byte[] payload) {
        ByteBuffer b = ByteBuffer.allocate(4096);
        b.put("HG20".getBytes(StandardCharsets.US_ASCII)).putInt(0);
        byte[] n = partName.getBytes(StandardCharsets.US_ASCII);
        ByteArrayOutputStream h = new ByteArrayOutputStream();
        h.write(n.length);
        h.writeBytes(n);
        h.writeBytes(new byte[4]);
        h.write(params.size());
        h.write(0);
        params.forEach((k, v) -> {
            h.write(k.length());
            h.write(v.length());
        });
        params.forEach((k, v) -> h.writeBytes((k + v).getBytes(StandardCharsets.US_ASCII)));
        b.putInt(h.size()).put(h.toByteArray());
        if (payload.length > 0) {
            b.putInt(payload.length).put(payload);
        }
        b.putInt(0).putInt(0);
        return java.util.Arrays.copyOf(b.array(), b.position());
    }

    private static Intake.Result take(byte[] bytes) throws Exception {
        try (Watchdog wd = new Watchdog(0, 0, () -> false);
                Staging stg = new Staging(java.nio.file.Files.createTempFile("aud", ".hg"))) {
            return Intake.bundle2(new ByteArrayInputStream(bytes), stg.writer, ExchangeLimits.of(HgLimits.builder().build()), wd);
        }
    }

    // R-58b: UTF-8 이 아닌 이름은 바이트마다 푼다(서로 다른 두 이름이 같아지지 않는다)
    @Test
    void bookmarkNamesThatAreNotUtf8AreDecodedByteByByte() throws Exception {
        ByteBuffer p = ByteBuffer.allocate(48);
        for (int c : new int[] {0xe9, 0xe8}) {
            p.put(new byte[20]).putShort((short) 2).put((byte) 'n').put((byte) c);
        }
        assertThat(take(bundle("BOOKMARKS", Map.of(), p.array())).bookmarks.keySet()).containsExactly("né", "nè");
    }

    // R-42: error:abort 는 원격의 글과 hint
    @Test
    void aRemoteAbortCarriesItsHint() {
        assertThatThrownBy(() -> take(bundle("ERROR:ABORT", Map.of("message", "boom", "hint", "try again"), new byte[0])))
                .hasMessage("remote error: boom (try again)");
    }

    // R-40f: between 의 답은 쌍마다 한 줄
    @Test
    void aBetweenAnswerWithoutItsLinesIsAProtocolError() {
        Peer peer = new Peer() {
            @Override
            public Map<String, String> capabilities() {
                return Map.of();
            }

            @Override
            public byte[] call(String cmd, Map<String, byte[]> args, long max) {
                return new byte[0];
            }

            @Override
            public InputStream stream(String cmd, Map<String, byte[]> args) {
                throw new UnsupportedOperationException();
            }

            @Override
            public InputStream rawStream(String cmd, Map<String, byte[]> args) {
                throw new UnsupportedOperationException();
            }

            @Override
            public String describe() {
                return "";
            }

            @Override
            public void close() {
            }
        };
        assertThatThrownBy(() -> new WireClient(peer, 100).between(java.util.List.<byte[][]>of(new byte[][] {new byte[20], new byte[20]})))
                .isInstanceOf(RemoteException.class);
    }

    // R-13a: 해석한 사용자, host, 경로의 제어 문자(C1 포함)
    @Test
    void sshPartsRejectEveryControlCharacter() {
        assertThatThrownBy(() -> RemoteUrl.parse("ssh://h/a%C2%85b")).isInstanceOf(RemoteException.class);
        assertThatThrownBy(() -> RemoteUrl.parse("ssh://u%C2%9B@h/a")).isInstanceOf(RemoteException.class);
    }

    // R-17, R-20: http 의 host 는 쓴 그대로 견준다
    @Test
    void anHttpHostKeepsItsCase() throws Exception {
        assertThat(RemoteUrl.parse("http://LocalHost:81/x").host()).isEqualTo("LocalHost");
        assertThat(RemoteUrl.parse("ssh://HostName/x").host()).isEqualTo("hostname");
    }

    // R-30: 숫자꼴이 아닌 이름은 숫자꼴로 거절하지 않는다. 허용한 주소의 localhost 는 연결한다
    @Test
    void namesThatOnlyLookHexadecimalAreResolvedAndAllowedLocalhostPasses() throws Exception {
        AddressGuard plain = new AddressGuard(AddressPolicy.defaults());
        try { // 이름 풀이가 되든 안 되든 숫자꼴이라는 까닭으로는 거절하지 않는다
            plain.check("http", "3d.beef.face", 80, "/");
        } catch (RemoteException e) {
            assertThat(e.getMessage()).isEqualTo(AddressGuard.UNRESOLVED);
        }
        assertThatThrownBy(() -> plain.check("http", "0x7f.0.0.1", 80, "/")).hasMessage("the host is not allowed");
        assertThatThrownBy(() -> plain.check("http", "127.1", 80, "/")).hasMessage("the host is not allowed");
        assertThatThrownBy(() -> plain.check("http", "localhost", 80, "/")).isInstanceOf(RemoteException.class);
        AddressGuard open = new AddressGuard(AddressPolicy.builder().allow("127.0.0.0/8").allow("::1").build());
        assertThat(open.check("http", "localhost", 80, "/").address().isLoopbackAddress()).isTrue();
    }
}
