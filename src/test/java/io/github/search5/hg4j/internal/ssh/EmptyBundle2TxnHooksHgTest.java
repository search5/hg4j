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
package io.github.search5.hg4j.internal.ssh;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S07 section 1 item 4: a bundle2 {@code unbundle} with no change parts still opens a transaction and runs the {@code
 * prewlock, prelock, pretxnopen, pretxnclose, txnclose} hooks, as hg does. Unlike hg, which overwrites {@code undo}
 * with an empty one, nothing changed here, so {@code undo} is left alone (S02 A-63, S13 X-10; an intentional
 * difference).
 */
class EmptyBundle2TxnHooksHgTest {
    private static byte[] i32(int v) {
        return ByteBuffer.allocate(4).putInt(v).array();
    }

    private static byte[] cat(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            o.writeBytes(p);
        }
        return o.toByteArray();
    }

    private static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static byte[] part(String type, byte[] params, byte[] payload) {
        byte[] h = cat(new byte[] {(byte) type.length()}, ascii(type), i32(7), params);
        return cat(i32(h.length), h, i32(payload.length), payload, i32(0));
    }

    private static byte[] request() {
        byte[] bundle = cat(ascii("HG20"), i32(0), part("replycaps", new byte[] {0, 0}, ascii("HG20\nchangegroup=01,02,03")), i32(0));
        return cat(ascii("unbundle\nheads 10\n666f726365"), ascii(bundle.length + "\n"), bundle, ascii("0\n"));
    }

    private static final List<String> HOOKS = List.of("prewlock", "prelock", "pretxnopen", "pretxnclose", "txnclose", "txnabort");

    private static Path repo(Path work, String name) throws Exception {
        Path repo = work.resolve(name);
        assertThat(TestHg.run(work, "init", repo.toString()).rc()).isZero();
        for (int i = 0; i < 2; i++) {
            Files.writeString(repo.resolve("f" + i), "x" + i + "\n");
            assertThat(TestHg.run(repo, "ci", "-qAm", "c" + i, "-u", "t", "-d", i + " 0").rc()).isZero();
        }
        StringBuilder rc = new StringBuilder("[hooks]\n");
        for (String h : HOOKS) {
            rc.append(h).append(" = echo ").append(h).append(" >> ").append(repo.resolve("hooklog")).append('\n');
        }
        Files.writeString(repo.resolve(".hg/hgrc"), rc.toString());
        return repo;
    }

    private static void send(Path repo, boolean real) throws Exception {
        if (real) {
            ProcessBuilder pb = new ProcessBuilder("bash", "-c", "ulimit -v 4000000; exec timeout 60 /usr/bin/hg -R \"$0\" serve --stdio",
                    repo.toString()).redirectErrorStream(true);
            pb.environment().put("HGRCPATH", "/dev/null");
            pb.environment().put("HGPLAIN", "1");
            Process p = pb.start();
            p.getOutputStream().write(request());
            p.getOutputStream().close();
            p.getInputStream().readAllBytes();
            p.waitFor(70, TimeUnit.SECONDS);
        } else {
            try (Hg hg = Hg.open(repo)) {
                HgSshServer.builder(hg, HgServerPolicy.defaults()).build()
                        .handle(new ByteArrayInputStream(request()), new ByteArrayOutputStream(), new ByteArrayOutputStream(), false);
            }
        }
    }

    private static String hooks(Path repo) throws Exception {
        Path log = repo.resolve("hooklog");
        return Files.exists(log) ? Files.readString(log).replace('\n', ' ').strip() : "";
    }

    @Test
    void emptyBundle2OpensATransactionLikeHgButKeepsTheUndo() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("emptyb2");
        try {
            Path real = repo(work, "real");
            Path ours = repo(work, "ours");
            send(real, true);
            Path undo = ours.resolve(".hg/store/undo");
            Path desc = ours.resolve(".hg/undo.desc");
            byte[] undoBefore = Files.readAllBytes(undo);
            byte[] descBefore = Files.readAllBytes(desc);
            send(ours, false);
            assertThat(hooks(ours)).isEqualTo(hooks(real)).isEqualTo("prewlock prelock pretxnopen pretxnclose txnclose");
            assertThat(Files.readAllBytes(undo)).as("A-63, X-10: 바뀐 것이 없으면 undo 를 덮지 않는다").isEqualTo(undoBefore);
            assertThat(Files.readAllBytes(desc)).isEqualTo(descBefore);
            assertThat(TestHg.run(ours, "log", "-T", "{rev}").out().strip()).isEqualTo("10");
            assertThat(Files.exists(ours.resolve(".hg/store/journal"))).isFalse();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
