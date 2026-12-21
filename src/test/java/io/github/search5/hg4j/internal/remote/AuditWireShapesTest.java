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

/** Mismatches found in S08 remote answers and address rules (AUD-B2b). */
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

    // R-58b: names that are not UTF-8 are decoded byte by byte, so two different names never collapse into one
    @Test
    void bookmarkNamesThatAreNotUtf8AreDecodedByteByByte() throws Exception {
        ByteBuffer p = ByteBuffer.allocate(48);
        for (int c : new int[] {0xe9, 0xe8}) {
            p.put(new byte[20]).putShort((short) 2).put((byte) 'n').put((byte) c);
        }
        assertThat(take(bundle("BOOKMARKS", Map.of(), p.array())).bookmarks.keySet()).containsExactly("né", "nè");
    }

    // R-42: an error:abort answer surfaces the remote text and its hint
    @Test
    void aRemoteAbortCarriesItsHint() {
        assertThatThrownBy(() -> take(bundle("ERROR:ABORT", Map.of("message", "boom", "hint", "try again"), new byte[0])))
                .hasMessage("remote error: boom (try again)");
    }

    // R-40f: the answer to between has one line per pair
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

    // R-13a: control characters (including C1) in the resolved user, host and path are rejected
    @Test
    void sshPartsRejectEveryControlCharacter() {
        assertThatThrownBy(() -> RemoteUrl.parse("ssh://h/a%C2%85b")).isInstanceOf(RemoteException.class);
        assertThatThrownBy(() -> RemoteUrl.parse("ssh://u%C2%9B@h/a")).isInstanceOf(RemoteException.class);
    }

    // R-17, R-20: the host of an http URL is compared exactly as written
    @Test
    void anHttpHostKeepsItsCase() throws Exception {
        assertThat(RemoteUrl.parse("http://LocalHost:81/x").host()).isEqualTo("LocalHost");
        assertThat(RemoteUrl.parse("ssh://HostName/x").host()).isEqualTo("hostname");
    }

    // R-30: a name that is not numeric-looking is not rejected as numeric-looking, and localhost on an allowed address connects
    @Test
    void namesThatOnlyLookHexadecimalAreResolvedAndAllowedLocalhostPasses() throws Exception {
        AddressGuard plain = new AddressGuard(AddressPolicy.defaults());
        try { // whether or not the name resolves, it is never rejected on the grounds of looking numeric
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
