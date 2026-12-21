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
 * S07 R-20 and D-1: on a publishing server, an already existing hidden draft contained in a changegroup does not become
 * public (hg makes it public and thereby visible). A draft that becomes public because it is an ancestor of a new
 * visible changeset behaves as in hg, per R-21.
 */
class HiddenDraftContainedPhaseHgTest {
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

    private static byte[] replycaps() {
        byte[] payload = ascii("HG20\nchangegroup=01,02,03");
        byte[] h = cat(new byte[] {9}, ascii("replycaps"), i32(7), new byte[] {0, 0});
        return cat(i32(h.length), h, i32(payload.length), payload, i32(0));
    }

    private static final String EVO = "[experimental]\nevolution = createmarkers,allowunstable\n";

    private static Path repo(Path work, String name, boolean withY) throws Exception {
        Path repo = work.resolve(name);
        assertThat(TestHg.run(work, "init", repo.toString()).rc()).isZero();
        Files.writeString(repo.resolve(".hg/hgrc"), EVO);
        String[] files = withY ? new String[] {"a", "x", "y"} : new String[] {"a", "x"};
        for (int i = 0; i < files.length; i++) {
            Files.writeString(repo.resolve(files[i]), files[i]);
            assertThat(TestHg.run(repo, "ci", "-qAm", files[i], "-u", "t", "-d", i + " 0").rc()).isZero();
            if (i == 0) {
                assertThat(TestHg.run(repo, "phase", "-p", "0").rc()).isZero();
            }
        }
        return repo;
    }

    private static String phases(Path repo) throws Exception {
        return TestHg.run(repo, "log", "--hidden", "-r", "all()", "-T", "{rev}:{phase} ").out().strip();
    }

    private static void send(Path repo, byte[] bundleFile, boolean real) throws Exception {
        byte[] body = cat(ascii("HG20"), i32(0), replycaps(), java.util.Arrays.copyOfRange(bundleFile, 8, bundleFile.length));
        byte[] request = cat(ascii("unbundle\nheads 10\n666f726365"), ascii(body.length + "\n"), body, ascii("0\n"));
        if (real) {
            ProcessBuilder pb = new ProcessBuilder("bash", "-c", "ulimit -v 4000000; exec timeout 60 /usr/bin/hg -R \"$0\" serve --stdio",
                    repo.toString()).redirectErrorStream(true);
            pb.environment().put("HGRCPATH", "/dev/null");
            pb.environment().put("HGPLAIN", "1");
            Process p = pb.start();
            p.getOutputStream().write(request);
            p.getOutputStream().close();
            p.getInputStream().readAllBytes();
            p.waitFor(70, TimeUnit.SECONDS);
        } else {
            try (Hg hg = Hg.open(repo)) {
                HgSshServer.builder(hg, HgServerPolicy.defaults()).build()
                        .handle(new ByteArrayInputStream(request), new ByteArrayOutputStream(), new ByteArrayOutputStream(), false);
            }
        }
    }

    private static Path prepared(Path work, String name, boolean withY, String bundleRevs, Path bundle) throws Exception {
        Path srv = repo(work, name, false);
        Path cli = repo(work, name + "-cli", withY);
        String x = TestHg.run(srv, "log", "-r", "1", "-T", "{node}").out().strip();
        assertThat(TestHg.run(srv, "up", "-q", "-r", "0").rc()).isZero();
        assertThat(TestHg.run(srv, "debugobsolete", x).rc()).isZero();
        assertThat(TestHg.run(cli, "bundle", "-q", "-t", "none-v2", "--base", "0", "-r", bundleRevs, bundle.toString()).rc()).isZero();
        return srv;
    }

    @Test
    void aHiddenDraftContainedInAPushStaysDraftOnAPublishingServer() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("hiddencontained");
        try {
            Path bundle = work.resolve("x.hg");
            Path ours = prepared(work, "ours", false, "1", bundle);
            assertThat(phases(ours)).isEqualTo("0:public 1:draft");
            send(ours, Files.readAllBytes(bundle), false);
            assertThat(phases(ours)).as("숨긴 draft 는 담겨 와도 public 이 되지 않는다(D-1)").isEqualTo("0:public 1:draft");
            assertThat(TestHg.run(ours, "log", "-r", "all()", "-T", "{rev} ").out().strip()).isEqualTo("0");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void aVisibleNewChildStillPublishesItsHiddenAncestorLikeHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("hiddenancestor");
        try {
            Path bundle = work.resolve("xy.hg");
            Path ours = prepared(work, "ours", true, "2", bundle);
            Path real = prepared(work, "real", true, "2", bundle);
            send(real, Files.readAllBytes(bundle), true);
            send(ours, Files.readAllBytes(bundle), false);
            assertThat(phases(real)).isEqualTo("0:public 1:public 2:public");
            assertThat(phases(ours)).isEqualTo(phases(real));
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
