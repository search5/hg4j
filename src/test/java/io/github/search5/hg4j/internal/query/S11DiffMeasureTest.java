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
package io.github.search5.hg4j.internal.query;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.model.FileDiff;
import io.github.search5.hg4j.query.DiffLimits;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S11 DF-31(재감사 2차 ② 공백, T-2; 측정용 태그 measure, {@code gradlew measureTest --tests '*S11DiffMeasureTest'}, 힙 -Xmx2g): 응용이 상한을 올리면
 * 한 쪽 256 MiB 파일의 diff 가 2 GiB 힙 안에서 된다(결과는 호출자의 OutputStream 에 바로 쓴다). 이 시험은 작성만 했고 돌리지 않았다.
 */
@Tag("measure")
class S11DiffMeasureTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);
    private static final long SIZE = 256L << 20;

    /** 줄마다 앞 8자리가 줄 번호(64바이트 줄). variant 1 은 마지막 줄의 줄 번호 뒤 첫 글자(줄의 9번째 글자)를 바꾼다. */
    private static FileContent generated(int variant) {
        return () -> new InputStream() {
            long done;

            @Override
            public int read() {
                byte[] b = new byte[1];
                return read(b, 0, 1) < 0 ? -1 : b[0] & 0xff;
            }

            @Override
            public int read(byte[] buf, int off, int len) {
                if (done >= SIZE) {
                    return -1;
                }
                int n = (int) Math.min(len, SIZE - done);
                for (int i = 0; i < n; i++) {
                    long p = done + i;
                    long col = p % 64;
                    long line = p / 64;
                    byte c;
                    if (col == 63) {
                        c = '\n';
                    } else if (col < 8) {
                        c = (byte) ('0' + (line / (long) Math.pow(10, 7 - col)) % 10);
                    } else {
                        c = (byte) 'x';
                    }
                    if (variant == 1 && p >= SIZE - 64 && col == 8) {
                        c = 'Y';
                    }
                    buf[off + i] = c;
                }
                done += n;
                return n;
            }
        };
    }

    @Test
    void df31ADiffOfA256MiBFileRunsWithin2GiBWhenTheApplicationRaisesTheLimits() throws Exception {
        Path work = SafeFiles.newTempDir("s11dfm");
        try {
            OpenOptions o = OpenOptions.defaults().environment(HgEnvironment.builder()
                    .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
            try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(o).call()) {
                NodeId a = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("a").setDate(WHEN)
                        .addChange(new FileChange.Put("big.txt", generated(0), null)).call().node();
                NodeId b = hg.commit().setParent(new ParentSpec.Node(a)).setUser(USER).setMessage("b").setDate(WHEN)
                        .addChange(new FileChange.Put("big.txt", generated(1), null)).call().node();
                long[] written = {0};
                try (var stream = hg.diff().setFrom(a).setTo(b)
                        .setLimits(DiffLimits.builder().sideMaxBytes(null).sideMaxLines(null).resultMaxBytes(null).resultMaxLines(null)
                                .requestTotalMaxBytes(null).requestTotalMaxLines(null).build())
                        .call()) {
                    for (FileDiff f : stream) {
                        f.writeText(new OutputStream() {
                            @Override
                            public void write(int x) {
                                written[0]++;
                            }

                            @Override
                            public void write(byte[] x, int off, int len) {
                                written[0] += len;
                            }
                        });
                    }
                    assertThat(stream.summary().files()).isEqualTo(1);
                }
                assertThat(written[0]).as("diff 글이 나왔다").isPositive();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
