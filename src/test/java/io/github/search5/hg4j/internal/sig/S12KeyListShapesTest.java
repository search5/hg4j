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
import org.bouncycastle.bcpg.ArmoredOutputStream;
import org.junit.jupiter.api.Test;

/** R3b2-29: shapes of the public key list supplied by the application (the same key twice, several armor blocks in one item, many keys, an item that is not a key, an empty list). The correct answer is what gpg {@code --import} accepts. */
class S12KeyListShapesTest {
    private static final byte[] TEXT = ("0123456789abcdef0123456789abcdef01234567\n").getBytes(StandardCharsets.US_ASCII);

    private static byte[] armorOf(byte[] binary) throws Exception {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        try (ArmoredOutputStream a = new ArmoredOutputStream(o)) {
            a.write(binary);
        }
        return o.toByteArray();
    }

    private static SigStatus status(PublicKeys keys, byte[] sig) {
        List<SigResult> r = SigVerifier.verify(keys, sig, TEXT, Instant.now());
        assertThat(r).hasSize(1);
        return r.get(0).status();
    }

    @Test
    void duplicatesMultipleArmorBlocksAndNonKeysInOneList() throws Exception {
        var a = KeyForge.ring("a <a@example.test>", KeyForge.Sub.WITH_BACKSIG);
        var b = KeyForge.ring("b <b@example.test>", KeyForge.Sub.NONE);
        byte[] sigA = KeyForge.sign(a.signing(), 0, TEXT);
        byte[] sigB = KeyForge.sign(b.signing(), 0, TEXT);
        List<String> warnings = new ArrayList<>();
        // the same key twice, two armor blocks in one item (both are read), and an item that is not a key (a signature packet) warns for that item only
        byte[] twoBlocks = new byte[armorOf(a.pub()).length + armorOf(b.pub()).length];
        System.arraycopy(armorOf(a.pub()), 0, twoBlocks, 0, armorOf(a.pub()).length);
        System.arraycopy(armorOf(b.pub()), 0, twoBlocks, armorOf(a.pub()).length, armorOf(b.pub()).length);
        PublicKeys keys = PublicKeys.load(List.of(a.pub(), a.pub(), twoBlocks, sigA, new byte[0]), warnings::add);
        assertThat(status(keys, sigA)).isEqualTo(SigStatus.GOOD);
        assertThat(status(keys, sigB)).isEqualTo(SigStatus.GOOD);
        assertThat(warnings).hasSize(2); // the signature-packet item and the empty item
        // an empty list
        assertThat(status(PublicKeys.load(List.of(), w -> { }), sigA)).isEqualTo(SigStatus.UNKNOWNKEY);
    }

    @Test
    void aVeryLongListIsLoadedAndTheRightKeyIsFound() throws Exception {
        List<byte[]> list = new ArrayList<>();
        byte[] sig = null;
        int n = 3000;
        for (int i = 0; i < n; i++) {
            var k = KeyForge.ring("k" + i + " <k@example.test>", KeyForge.Sub.NONE);
            list.add(k.pub());
            if (i == n - 1) {
                sig = KeyForge.sign(k.signing(), 0, TEXT);
            }
        }
        long t0 = System.nanoTime();
        PublicKeys keys = PublicKeys.load(list, w -> { });
        long loadMillis = (System.nanoTime() - t0) / 1_000_000;
        assertThat(status(keys, sig)).isEqualTo(SigStatus.GOOD);
        assertThat(loadMillis).as("3000 키를 읽는 데 걸린 ms").isLessThan(60_000);
    }
}
