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
package io.github.search5.hg4j.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.internal.TestHg;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import vectors.SafeFiles;

/**
 * Unbundle of a large file (the streaming path) also reuses the received delta instead of recomputing it (recomputing would cut the whole file into pieces for every revision,
 * taking tens of times as long as hg). The delta from hg covers the whole changed line, while one computed by this library covers only the few changed bytes, so the stored size tells them apart.
 */
class LargeReceivedDeltaReuseTest {
    /** 9 MiB: the path that loads data into the heap to choose the storage form. 33 MiB: the path that streams the text through to the end. */
    @ParameterizedTest
    @ValueSource(ints = {9, 33})
    void theReceivedDeltaIsStored(int mib) throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("recv-delta");
        try {
            Path src = Files.createDirectory(work.resolve("src"));
            assertThat(TestHg.run(src, "init").rc()).isZero();
            Random rnd = new Random(1);
            byte[] text = new byte[mib << 20];
            for (int i = 0; i < text.length; i++) {
                text[i] = i % 4096 == 4095 ? (byte) '\n' : (byte) ('!' + rnd.nextInt(90));
            }
            Files.write(src.resolve("f"), text);
            assertThat(TestHg.run(src, "commit", "-Am", "0").rc()).isZero();
            text[(text.length / 2) + 2000] = ' ';
            Files.write(src.resolve("f"), text);
            assertThat(TestHg.run(src, "commit", "-m", "1").rc()).isZero();
            Path bundle = work.resolve("b.hg");
            assertThat(TestHg.run(src, "bundle", "--all", "--type", "none-v2", bundle.toString()).rc()).isZero();

            Path dst = work.resolve("dst");
            try (Hg hg = Hg.init().setDirectory(dst).call()) {
                hg.unbundle().setSource(bundle).call();
            }
            // split index (.i): 64 bytes per entry, and 4 bytes in its 8-byte slot hold the length of the stored chunk
            byte[] index = Files.readAllBytes(dst.resolve(".hg/store/data/f.i"));
            assertThat(index).hasSize(128);
            long stored = java.nio.ByteBuffer.wrap(index, 64 + 8, 4).getInt();
            assertThat(stored).as("둘째 개정의 저장 조각 바이트(보낸 줄 delta 는 약 4 KiB 줄 하나)").isGreaterThan(1000).isLessThan(8192);
            var verify = TestHg.run(dst, "verify", "-q");
            assertThat(verify.rc()).as(verify.out()).isZero();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /**
     * For a large file (the streaming path), {@code setVerifyReceived(false)} (S08 R-51b): text produced by a delta is stored as is even if it does not match the node (as in real hg),
     * while the default (on) rejects it. Structural checks still apply with verification off.
     */
    @ParameterizedTest
    @ValueSource(ints = {9, 33})
    void verifyReceivedOffStoresACorruptLargeRevision(int mib) throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("recv-noverify");
        try {
            Path src = Files.createDirectory(work.resolve("src"));
            assertThat(TestHg.run(src, "init").rc()).isZero();
            Random rnd = new Random(2);
            byte[] text = new byte[mib << 20];
            for (int i = 0; i < text.length; i++) {
                text[i] = i % 4096 == 4095 ? (byte) '\n' : (byte) ('!' + rnd.nextInt(90));
            }
            Files.write(src.resolve("f"), text);
            assertThat(TestHg.run(src, "commit", "-Am", "0").rc()).isZero();
            int at = (text.length / 2) + 2000;
            byte[] marker = java.util.Arrays.copyOfRange(text, at - 40, at + 40);
            text[at] = (byte) (text[at] == '#' ? '$' : '#');
            Files.write(src.resolve("f"), text);
            assertThat(TestHg.run(src, "commit", "-m", "1").rc()).isZero();
            byte[] changed = java.util.Arrays.copyOfRange(text, at - 40, at + 40);
            Path bundle = work.resolve("b.hg");
            assertThat(TestHg.run(src, "bundle", "--all", "--type", "none-v2", bundle.toString()).rc()).isZero();
            byte[] raw = Files.readAllBytes(bundle);
            int pos = indexOf(raw, changed);
            assertThat(pos).as("받은 글 안의 바뀐 줄").isGreaterThanOrEqualTo(0);
            raw[pos + 40] = (byte) (raw[pos + 40] == 'Z' ? 'Y' : 'Z'); // change one character so the text no longer matches the node
            Path bad = work.resolve("bad.hg");
            Files.write(bad, raw);
            assertThat(marker).hasSize(80);

            Path on = work.resolve("on");
            try (Hg hg = Hg.init().setDirectory(on).call()) {
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> hg.unbundle().setSource(bad).call())
                        .isInstanceOf(io.github.search5.hg4j.errors.HgFormatException.class);
            }
            Path off = work.resolve("off");
            try (Hg hg = Hg.init().setDirectory(off).call()) {
                hg.unbundle().setSource(bad).setVerifyReceived(false).call();
            }
            var verify = TestHg.run(off, "verify", "-q");
            assertThat(verify.rc()).as("끈 채 받은 글은 verify 가 알린다: " + verify.out()).isNotZero();
            assertThat(verify.out()).contains("integrity check failed");
            // structural checks apply even with verification off: a truncated bundle is rejected
            Path cut = work.resolve("cut.hg");
            Files.write(cut, java.util.Arrays.copyOf(raw, raw.length - 200));
            Path off2 = work.resolve("off2");
            try (Hg hg = Hg.init().setDirectory(off2).call()) {
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> hg.unbundle().setSource(cut).setVerifyReceived(false).call())
                        .isInstanceOf(io.github.search5.hg4j.errors.HgException.class);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static int indexOf(byte[] hay, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= hay.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }
}
