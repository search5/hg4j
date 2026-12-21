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
package io.github.search5.hg4j.internal.exchange;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.internal.TestHg;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import vectors.HgRecording;
import vectors.SafeFiles;

/**
 * Verifies the encoding of bundle2 part parameter values (S04 E-11: values are raw bytes). The parameter bytes of an {@code ERROR:ABORT} part produced by a real hg 7.2
 * are compared with the bytes this library writes, and a bundle written by this library is read back by hg and the result compared. The observations come from the recording {@code partparam-encoding.jsonl.xz}
 * (replayed by default; with {@code HG4J_HG_LIVE=1} the scenes are re-recorded against a real hg).
 */
class PartParamEncodingHgTest {
    private static final String HG = "/usr/bin/hg";
    private static final String MESSAGE = "한글 café end";
    private static final String HINT = "é한 hint";

    /** The bytes (hex) a server sent from the {@code message} parameter onward when an hg client over ssh received an abort raised by the server's {@code pretxnchangegroup} hook. */
    private static Map<String, Object> hgWrites(Path work) throws Exception {
        Path srv = work.resolve("srv");
        Path cli = work.resolve("cli");
        assertThat(TestHg.run(work, "init", srv.toString()).rc()).isZero();
        assertThat(TestHg.run(work, "init", cli.toString()).rc()).isZero();
        Files.writeString(cli.resolve("a"), "a\n");
        assertThat(TestHg.run(cli, "add", "a").rc()).isZero();
        assertThat(TestHg.run(cli, "commit", "-m", "x").rc()).isZero();
        Path hook = work.resolve("hook.py");
        Files.writeString(hook, "from mercurial import error\ndef h(ui, repo, **kw):\n    raise error.Abort(b'\\xed\\x95\\x9c\\xea\\xb8\\x80 caf\\xc3\\xa9 end', hint=b'\\xc3\\xa9\\xed\\x95\\x9c hint')\n");
        Files.writeString(srv.resolve(".hg/hgrc"), "[hooks]\npretxnchangegroup.x = python:" + hook + ":h\n");
        Path cap = work.resolve("out.bin");
        Path ssh = work.resolve("ssh.sh");
        Files.writeString(ssh, "#!/bin/sh\nshift\nexec sh -c \"$*\" | tee " + cap + "\n");
        Files.setPosixFilePermissions(ssh, PosixFilePermissions.fromString("rwxr-xr-x"));
        TestHg.run(cli, "push", "--ssh", ssh.toString(), "--remotecmd", HG, "ssh://h/" + srv);
        byte[] all = Files.readAllBytes(cap);
        int at = indexOf(all, "ERROR:ABORT".getBytes(StandardCharsets.US_ASCII), 0);
        assertThat(at).as("hg 가 ERROR:ABORT 파트를 보냄").isGreaterThan(0);
        int m = indexOf(all, "message".getBytes(StandardCharsets.US_ASCII), at);
        int end = indexOf(all, "hint".getBytes(StandardCharsets.UTF_8), m);
        end = indexOf(all, "hint".getBytes(StandardCharsets.UTF_8), end + 4) + 4;
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("params", HexFormat.of().formatHex(all, m, end));
        return o;
    }

    private static int indexOf(byte[] a, byte[] pat, int from) {
        outer:
        for (int i = from; i + pat.length <= a.length; i++) {
            for (int j = 0; j < pat.length; j++) {
                if (a[i + j] != pat[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    private static byte[] ours() throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        try (Bundle2Writer w = Bundle2Writer.create(o, Bundle2Writer.Compression.NONE)) {
            w.writePart("ERROR:ABORT", List.of(PartParam.mandatory("message", MESSAGE), PartParam.advisory("hint", HINT)), new byte[0]);
            w.finish();
        }
        return o.toByteArray();
    }

    @Test
    void 파트_파라미터_값은_글의_UTF8_바이트로_hg_와_같다() throws Exception {
        HgRecording rec = HgRecording.open("partparam-encoding", HG);
        assumeTrue(rec.hgAvailable() || rec.hasRecordings(), "hg 도 녹화도 없음");
        Path work = SafeFiles.newTempDir("partparam");
        try {
            Map<String, Object> hg = rec.obtain("hg-writes-abort", "pretxnchangegroup abort " + MESSAGE + " / " + HINT, () -> hgWrites(work));
            byte[] want = HexFormat.of().parseHex((String) hg.get("params"));
            byte[] mine = ours();
            assertThat(indexOf(mine, want, 0)).as("hg 가 보낸 message, hint 파라미터 바이트가 우리 출력 안에 그대로 있음").isGreaterThan(0);
            assertThat(new String(want, StandardCharsets.UTF_8)).contains(MESSAGE).contains(HINT);
            assertThat(new String(mine, StandardCharsets.UTF_8)).doesNotContain("?");
        } finally {
            SafeFiles.deleteTree(work);
        }
        rec.flush(false);
        assertThat(rec.mismatches()).isEmpty();
    }

    @Test
    void 우리가_만든_비ASCII_abort_bundle을_hg_가_같은_글로_읽는다() throws Exception {
        HgRecording rec = HgRecording.open("partparam-encoding", HG);
        assumeTrue(rec.hgAvailable() || rec.hasRecordings(), "hg 도 녹화도 없음");
        Path work = SafeFiles.newTempDir("partparam2");
        try {
            byte[] bundle = ours();
            Map<String, Object> hg = rec.obtain("hg-reads-abort", "unbundle ERROR:ABORT " + HgRecording.sha256(new String(bundle, StandardCharsets.ISO_8859_1)), () -> {
                Path repo = work.resolve("r");
                assertThat(TestHg.run(work, "init", repo.toString()).rc()).isZero();
                Path f = work.resolve("a.hg");
                Files.write(f, bundle);
                Path out = work.resolve("o.txt");
                ProcessBuilder pb = new ProcessBuilder("bash", "-c", "ulimit -v 4000000; exec " + HG + " -R " + repo + " unbundle " + f + " >" + out + " 2>&1")
                        .directory(work.toFile());
                pb.environment().put("HGRCPATH", "/dev/null");
                pb.environment().put("HGPLAIN", "1");
                pb.environment().put("LC_ALL", "C");
                Process p = pb.start();
                assertThat(p.waitFor(120, TimeUnit.SECONDS)).isTrue();
                Map<String, Object> o = new LinkedHashMap<>();
                o.put("out", HexFormat.of().formatHex(Files.readAllBytes(out)));
                return o;
            });
            String text = new String(HexFormat.of().parseHex((String) hg.get("out")), StandardCharsets.UTF_8);
            assertThat(text).contains(MESSAGE);
        } finally {
            SafeFiles.deleteTree(work);
        }
        rec.flush(false);
        assertThat(rec.mismatches()).isEmpty();
    }
}
