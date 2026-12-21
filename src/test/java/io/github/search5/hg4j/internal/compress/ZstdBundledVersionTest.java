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
package io.github.search5.hg4j.internal.compress;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.luben.zstd.util.ZstdVersion;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * Checks the bundled libzstd version (D3b). zstd-jni has no public call that returns the libzstd version, and the Linux {@code .so} has its version string stripped.
 * So the test reads the Windows amd64 DLL in the same jar <b>as data only</b> (it is never executed) and asserts on the version string found there.
 */
class ZstdBundledVersionTest {
    private static final String MIN_ZSTD = "1.6.0";

    @Test
    void zstd_jni_판이_보안_수정_판_이상이다() {
        String[] p = ZstdVersion.VERSION.split("[.-]");
        long v = Long.parseLong(p[0]) * 1_000_000L + Long.parseLong(p[1]) * 10_000L + Long.parseLong(p[2]) * 100L
                + Long.parseLong(p[3]);
        assertThat(v).as("zstd-jni %s", ZstdVersion.VERSION).isGreaterThanOrEqualTo(1_060_001L);
    }

    @Test
    void 번들_네이티브가_libzstd_1_6_0_이고_1_5_7_이_아니다() throws IOException {
        String res = "/win/amd64/libzstd-jni-" + ZstdVersion.VERSION + ".dll";
        byte[] dll;
        try (InputStream in = ZstdVersion.class.getResourceAsStream(res)) {
            assertThat(in).as("jar 안의 %s", res).isNotNull();
            dll = in.readAllBytes();
        }
        String text = new String(dll, StandardCharsets.ISO_8859_1);
        assertThat(text).contains(MIN_ZSTD + "\0").contains("ZSTD_versionString");
        assertThat(text).doesNotContain("1.5.7");
    }
}
