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

import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** S05 W-38: compares empty items in a {@code batch} request, sent through the SSH transport layer, with the answer of hg {@code serve --stdio}. */
class SshBatchEmptyItemHgTest {

    private static String serve(Path dir, byte[] in) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("bash", "-c", "ulimit -v 4000000; exec /usr/bin/hg -R \"$0\" serve --stdio", dir.toString());
        pb.environment().put("HGRCPATH", "/dev/null");
        pb.environment().put("HGPLAIN", "1");
        pb.redirectError(ProcessBuilder.Redirect.DISCARD);
        Process p = pb.start();
        p.getOutputStream().write(in);
        p.getOutputStream().close();
        byte[] out = p.getInputStream().readAllBytes();
        assertThat(p.waitFor(60, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        return new String(out, StandardCharsets.ISO_8859_1);
    }

    @Test
    void 빈_항목이_든_batch_의_SSH_답이_hg_와_같다(@TempDir Path dir) throws Exception {
        assumeTrue(TestHg.available(), "hg 없음");
        assertThat(TestHg.run(dir, "init", ".").rc()).isZero();
        assertThat(TestHg.run(dir, "debugbuilddag", "+2").rc()).isZero();
        List<String> diffs = new ArrayList<>();
        try (Hg h = Hg.open(dir, OpenOptions.defaults())) {
            HgSshServer server = HgSshServer.builder(h, HgServerPolicy.defaults()).build();
            for (String cmds : new String[] {"", ";", ";heads ", "heads ;", "heads ;;heads ", "heads ", "heads ; ;heads "}) {
                byte[] in = ("batch\n* 0\ncmds " + cmds.length() + "\n" + cmds).getBytes(StandardCharsets.US_ASCII);
                String want = serve(dir, in);
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                server.handle(new ByteArrayInputStream(in), out, new ByteArrayOutputStream(), false);
                String got = out.toString(StandardCharsets.ISO_8859_1);
                if (!want.equals(got)) {
                    diffs.add("'" + cmds + "'\n  hg: " + want.replace("\n", "\\n") + "\n  우리: " + got.replace("\n", "\\n"));
                }
            }
        }
        assertThat(diffs).isEmpty();
    }
}
