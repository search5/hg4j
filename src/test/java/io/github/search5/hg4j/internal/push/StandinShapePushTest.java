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
package io.github.search5.hg4j.internal.push;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.wire.WireOptions;
import io.github.search5.hg4j.internal.wire.WireRequest;
import io.github.search5.hg4j.internal.wire.WireServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S07 R-121a: a server that uses largefiles rejects a malformed standin, that is, one whose content outside surrounding ASCII whitespace is not a 40-character hash. */
class StandinShapePushTest {
    private static final byte[] OBJECT = "large\n".getBytes(StandardCharsets.US_ASCII);

    private static String push(Path work, String name, byte[] standin) throws Exception {
        Path src = work.resolve(name + "-src");
        Files.createDirectories(src.resolve(".hglf"));
        assertThat(TestHg.run(src, "init").rc()).isZero();
        Files.write(src.resolve(".hglf/x"), standin);
        assertThat(TestHg.run(src, "commit", "-Am", "s", "-u", "t", "-d", "0 0").rc()).isZero();
        Path body = work.resolve(name + ".hg");
        assertThat(TestHg.run(src, "bundle", "-a", "-t", "none-v1", body.toString()).rc()).isZero();

        Path dst = work.resolve(name + "-dst");
        Files.createDirectories(dst);
        assertThat(TestHg.run(dst, "init").rc()).isZero();
        Files.writeString(dst.resolve(".hg/hgrc"), "[extensions]\nlargefiles =\n");
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(OBJECT));
        Files.createDirectories(dst.resolve(".hg/largefiles"));
        Files.write(dst.resolve(".hg/largefiles").resolve(hash), OBJECT);

        WireServer server = new WireServer(
                OpenRepo.open(dst, io.github.search5.hg4j.HgEnvironment.builder().build()), new WireOptions());
        WireRequest req = WireRequest.of("unbundle", WireRequest.Transport.HTTP);
        req.arg("heads", "666f726365".getBytes(StandardCharsets.US_ASCII));
        req.body(new ByteArrayInputStream(Files.readAllBytes(body)));
        try (var resp = server.execute(req)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            resp.writeTo(out);
            return out.toString(StandardCharsets.ISO_8859_1);
        }
    }

    @Test
    void aStandinMustBeAHashSurroundedOnlyByAsciiSpace() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("standin-");
        try {
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(OBJECT));
            assertThat(push(work, "good", (hash + "\n").getBytes(StandardCharsets.US_ASCII))).startsWith("1\n");
            assertThat(push(work, "nul", ("\u0001" + hash + "\u0001").getBytes(StandardCharsets.US_ASCII))).as("제어 문자")
                    .startsWith("0\n");
            byte[] big = new byte[9 << 20];
            Arrays.fill(big, (byte) 'a');
            assertThat(push(work, "big", big)).as("긴 내용").startsWith("0\n");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
