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
package io.github.search5.hg4j.internal.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.VerifyReport;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S15 V-9 와 V-10: 손상 항목이 수십만 건이어도 보고서에 담는 것은 상한까지이고 힙(-Xmx256m)이 늘지 않으며 센 값은 정확하다. 파일 30만 개를
 * 가리키는 manifest 와 changeset 만 있고 filelog 가 하나도 없는 저장소(항목마다 filelog 없음 오류 1건 이상)를 직접 만든다.
 * 100만 건짜리 실측은 M1m 사본의 filelog 데이터를 0 으로 덮어 따로 했다.
 */
@Tag("heavy")
class VerifyManyErrorsHeavyTest {
    private static final int FILES = 300_000;

    private static byte[][] oneRevlog(byte[] text) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        md.update(new byte[40]);
        md.update(text);
        byte[] n = md.digest();
        ByteBuffer b = ByteBuffer.allocate(64 + 1 + text.length);
        b.putInt(0x00010001).putInt(0);
        b.putInt(1 + text.length).putInt(text.length).putInt(0).putInt(0).putInt(-1).putInt(-1);
        b.put(n).put(new byte[12]);
        b.put((byte) 'u').put(text);
        return new byte[][] {b.array(), n};
    }

    @Test
    void 항목이_수십만_건이어도_보고는_상한까지이고_센_값은_정확하다() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("vme");
        try {
            TestHg.Out o = TestHg.run(work, "init", "r");
            assertThat(o.rc()).as(o.out()).isZero();
            Path store = work.resolve("r/.hg/store");
            ByteArrayOutputStream mf = new ByteArrayOutputStream();
            ByteArrayOutputStream names = new ByteArrayOutputStream();
            String fnode = "11".repeat(20);
            for (int i = 0; i < FILES; i++) {
                byte[] name = String.format("d%03d/f%06d.txt", i % 1000, i).getBytes(StandardCharsets.US_ASCII);
                // 이름은 폴더 번호, 파일 번호 순으로 만들고, 매니페스트 줄과 파일 목록은 아래에서 이름 바이트순으로 다시 정렬한다
                mf.writeBytes(name);
                mf.write(0);
                mf.writeBytes(fnode.getBytes(StandardCharsets.US_ASCII));
                mf.write('\n');
                names.writeBytes(name);
                names.write('\n');
            }
            byte[][] m = oneRevlog(sortedLines(mf.toByteArray()));
            Files.write(store.resolve("00manifest.i"), m[0]);
            ByteArrayOutputStream cs = new ByteArrayOutputStream();
            cs.writeBytes((HexFormat.of().formatHex(m[1]) + "\nt\n0 0\n").getBytes(StandardCharsets.US_ASCII));
            cs.writeBytes(sortedNames(names.toByteArray()));
            cs.writeBytes("\nmsg".getBytes(StandardCharsets.US_ASCII));
            Files.write(store.resolve("00changelog.i"), oneRevlog(cs.toByteArray())[0]);
            try (Hg hg = Hg.open(work.resolve("r"))) {
                VerifyReport r = hg.verify().setMaxKeptProblems(5).setLockless(true).call();
                assertThat(r.errorCount()).as("filelog 없음 오류가 파일마다 1건 이상").isGreaterThanOrEqualTo(FILES);
                assertThat(r.files()).isEqualTo(FILES);
                assertThat(r.changesets()).isEqualTo(1);
                assertThat(r.problems()).hasSize(5);
                assertThat(r.problemsTruncated()).isTrue();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static byte[] sortedLines(byte[] text) {
        java.util.List<byte[]> lines = new java.util.ArrayList<>();
        int s = 0;
        for (int i = 0; i < text.length; i++) {
            if (text[i] == '\n') {
                lines.add(java.util.Arrays.copyOfRange(text, s, i + 1));
                s = i + 1;
            }
        }
        lines.sort(java.util.Arrays::compareUnsigned);
        ByteArrayOutputStream out = new ByteArrayOutputStream(text.length);
        lines.forEach(out::writeBytes);
        return out.toByteArray();
    }

    private static byte[] sortedNames(byte[] text) {
        return sortedLines(text);
    }
}
