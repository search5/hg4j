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
 * 큰 파일(흘려 적용하는 길)의 unbundle 도 받은 delta 를 다시 계산하지 않고 쓴다(다시 계산하면 개정마다 파일 전체를 토막 내어
 * hg 의 수십 배 시간이 든다). 보낸 hg 의 delta 는 바뀐 줄 전체이고 이 라이브러리가 계산하면 바뀐 몇 바이트라 저장 크기로 구분한다.
 */
class LargeReceivedDeltaReuseTest {
    /** 9 MiB: 힙에 올려 저장 방식을 고르는 길. 33 MiB: 글을 끝까지 흘리는 길. */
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
            // 분리형 색인(.i): 항목 64바이트, 그 8바이트 자리의 4바이트가 저장 조각 길이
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
     * 큰 파일(흘려 적용하는 길)에서 {@code setVerifyReceived(false)}(S08 R-51b): 델타가 만든 글이 node 와 달라도 그대로 저장하고(실제 hg 와 같다)
     * 켠 기본값은 거절한다. 구조 검사는 끈 상태에서도 그대로다.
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
            raw[pos + 40] = (byte) (raw[pos + 40] == 'Z' ? 'Y' : 'Z'); // node 와 맞지 않게 한 글자를 바꾼다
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
            // 끈 상태에서도 구조 검사: 잘린 bundle 은 거절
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
