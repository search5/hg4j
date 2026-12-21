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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.transport.Credentials;
import io.github.search5.hg4j.transport.SshHostVerification;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * R3b2-08 (S08 section 7): an SSH remote answers the handshake ({@code hello} and {@code between}) with a malformed shape. A Python filter that
 * wraps a real {@code hg serve --stdio} and rewrites only the first two answers (the hello answer and the between answer) serves as the fake
 * server: the real hg client calls it through a script given with {@code --ssh}, and this library runs the same filter through the {@code Backend}
 * of {@code RemoteFixtures.SshHg}. For each manipulation the test compares whether the pull succeeds and which revisions arrive. Manipulations
 * that would leave a reader waiting forever (announcing a huge length, omitting an answer) are not included, because both sides would run until
 * their deadline.
 */
class SshHandshakeShapesHgTest {
    private static Path work;
    private static Path src;
    private static Path filter;
    private static Path fakeSsh;

    private static final String FILTER = String.join("\n",
            "import subprocess, sys, threading, os",
            "mode, repo = sys.argv[1], sys.argv[2]",
            "p = subprocess.Popen(['hg', '-R', repo, 'serve', '--stdio'], stdin=subprocess.PIPE, stdout=subprocess.PIPE)",
            "def pump():",
            "    try:",
            "        while True:",
            "            b = os.read(0, 65536)",
            "            if not b: break",
            "            p.stdin.write(b); p.stdin.flush()",
            "    except Exception: pass",
            "    try: p.stdin.close()",
            "    except Exception: pass",
            "threading.Thread(target=pump, daemon=True).start()",
            "out = sys.stdout.buffer",
            "def readframe():",
            "    line = p.stdout.readline()",
            "    n = int(line)",
            "    return p.stdout.read(n)",
            "def frame(d): return str(len(d)).encode() + b'\\n' + d",
            "hello = readframe()",
            "between = readframe()",
            "if mode == 'junk-before': out.write(b'Welcome to the server\\n')",
            "if mode == 'junk-before-nonl': out.write(b'junk')",
            "if mode == 'junk-two-lines': out.write(b'line one\\nline two\\n')",
            "if mode == 'hello-no-caps': hello = b'nothing: here\\n'",
            "if mode == 'hello-empty': hello = b''",
            "if mode == 'hello-only-prefix': hello = b'capabilities: \\n'",
            "if mode == 'hello-no-trailing-newline': hello = hello.rstrip(b'\\n')",
            "if mode == 'hello-prefix-upper': hello = hello.replace(b'capabilities:', b'CAPABILITIES:', 1)",
            "if mode == 'hello-extra-line-first': hello = b'x: y\\n' + hello",
            "if mode == 'hello-no-batch': hello = hello.replace(b'batch ', b'')",
            "if mode == 'hello-two-caps': hello = hello + hello.replace(b'batch ', b'')",
            "if mode == 'hello-two-caps-first-empty': hello = b'capabilities: \\n' + hello",
            "if mode == 'hello-two-caps-second-empty': hello = hello + b'capabilities: \\n'",
            "if mode == 'junk-non-utf8': out.write(b'\\xff\\xfe\\x80 banner\\n')",
            "if mode == 'junk-nul': out.write(b'a\\x00b\\n')",
            "if mode == 'junk-long-line': out.write(b'x' * 900000 + b'\\n')",
            "if mode == 'junk-over-limit': out.write(b'x' * 2000000 + b'\\n')",
            "if mode == 'hello-negative-len':",
            "    out.write(b'-1\\n'); out.flush(); sys.exit(0)",
            "if mode == 'hello-caps-no-space': hello = hello.replace(b'capabilities: ', b'capabilities:', 1)",
            "if mode == 'hello-caps-mid-line': hello = b'zz ' + hello",
            "if mode == 'hello-caps-space-before-colon': hello = hello.replace(b'capabilities:', b'capabilities :', 1)",
            "if mode == 'hello-crlf': hello = hello.replace(b'\\n', b'\\r\\n')",
            "if mode == 'hello-caps-cr-after-colon': hello = hello.replace(b'capabilities: ', b'capabilities:\\r', 1)",
            "if mode == 'hello-caps-leading-space': hello = b' ' + hello",
            "if mode == 'between-empty': between = b''",
            "if mode == 'between-two': between = b'xx'",
            "if mode == 'between-no-newline': between = b'1'",
            "if mode == 'between-other-char': between = b'x'",
            "if mode == 'hello-garbage-len':",
            "    out.write(b'abc\\n'); out.flush(); sys.exit(0)",
            "if mode == 'between-garbage-len':",
            "    out.write(frame(hello)); out.write(b'abc\\n'); out.flush(); sys.exit(0)",
            "if mode == 'between-negative-len':",
            "    out.write(frame(hello)); out.write(b'-1\\n'); out.flush(); sys.exit(0)",
            "if mode == 'between-first':",
            "    out.write(frame(between)); out.write(frame(hello))",
            "else:",
            "    out.write(frame(hello)); out.write(frame(between))",
            "out.flush()",
            "while True:",
            "    b = p.stdout.read1(65536) if hasattr(p.stdout, 'read1') else p.stdout.read(65536)",
            "    if not b: break",
            "    out.write(b); out.flush()",
            "");

    @BeforeAll
    static void build() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        work = SafeFiles.newTempDir("sshhs-");
        src = work.resolve("src");
        assertThat(TestHg.run(work, "init", src.toString()).rc()).isZero();
        for (int i = 1; i <= 3; i++) {
            Files.writeString(src.resolve("f" + i), "x" + i + "\n");
            assertThat(TestHg.run(src, "add", "f" + i).rc()).isZero();
            assertThat(TestHg.run(src, "commit", "-m", "c" + i).rc()).isZero();
        }
        filter = work.resolve("filter.py");
        Files.writeString(filter, FILTER);
        fakeSsh = work.resolve("fakessh.sh");
        Files.writeString(fakeSsh, "#!/bin/bash\nexec python3 -I \"$FAKE_FILTER\" \"$FAKE_MODE\" \"$FAKE_REPO\"\n");
        assertThat(fakeSsh.toFile().setExecutable(true)).isTrue();
    }

    @AfterAll
    static void clean() throws Exception {
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    private record Obs(boolean ok, String revs) {}

    private static Obs hgClient(String name, String mode) throws Exception {
        Path dst = work.resolve("h-" + name);
        assertThat(TestHg.run(work, "init", dst.toString()).rc()).isZero();
        ProcessBuilder pb = new ProcessBuilder("bash", "-c", "ulimit -v 4000000; exec /usr/bin/hg --config ui.ssh=\"$FAKE_SSH\" -R \"$DST\" pull -q ssh://u@127.0.0.1:2222/x")
                .directory(work.toFile()).redirectErrorStream(true).redirectOutput(work.resolve("hg-" + name + ".log").toFile());
        pb.environment().put("HGRCPATH", "/dev/null");
        pb.environment().put("HGPLAIN", "1");
        pb.environment().put("FAKE_SSH", fakeSsh.toString());
        pb.environment().put("FAKE_FILTER", filter.toString());
        pb.environment().put("FAKE_MODE", mode);
        pb.environment().put("FAKE_REPO", src.toString());
        pb.environment().put("DST", dst.toString());
        Process p = pb.start();
        boolean done = p.waitFor(10, TimeUnit.SECONDS);
        if (!done) {
            p.destroyForcibly(); // waiting forever for an answer counts as a failure (this library fails at its deadline as well)
            p.waitFor(10, TimeUnit.SECONDS);
        }
        return new Obs(done && p.exitValue() == 0, TestHg.run(dst, "log", "-T", "{rev} ").out().trim());
    }

    private static Obs ours(String name, String mode) throws Exception {
        Path dst = work.resolve("o-" + name);
        assertThat(TestHg.run(work, "init", dst.toString()).rc()).isZero();
        HgEnvironment env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
        boolean ok = true;
        try (RemoteFixtures.SshHg ssh = new RemoteFixtures.SshHg(work.resolve("k-" + name).toFile().mkdirs() ? work.resolve("k-" + name) : work,
                (cmd, in, out, err) -> filterServe(mode, in, out, err));
                Hg h = Hg.open(dst, OpenOptions.defaults().environment(env))) {
            Credentials cred = Credentials.sshKey("u", ssh.clientKeyFile, null, new SshHostVerification.PinnedFingerprints(Set.of(ssh.hostFingerprint)));
            h.pull().setSource("ssh://u@127.0.0.1:" + ssh.port + "/x").setCredentials(cred).setTimeout(Duration.ofSeconds(30)).call();
        } catch (Throwable t) {
            ok = false;
        }
        return new Obs(ok, TestHg.run(dst, "log", "-T", "{rev} ").out().trim());
    }

    private static void filterServe(String mode, InputStream in, OutputStream out, OutputStream err) throws IOException {
        ProcessBuilder pb = new ProcessBuilder("bash", "-c", "ulimit -v 4000000; exec python3 -I \"$0\" \"$1\" \"$2\"", filter.toString(), mode,
                src.toString()).redirectError(ProcessBuilder.Redirect.DISCARD);
        pb.environment().put("HGRCPATH", "/dev/null");
        Process p = pb.start();
        Thread up = new Thread(() -> {
            try (OutputStream pin = p.getOutputStream()) {
                byte[] b = new byte[65536];
                int n;
                while ((n = in.read(b)) >= 0) {
                    pin.write(b, 0, n);
                    pin.flush();
                }
            } catch (IOException e) {
                // the connection was cut; nothing more to forward
            }
        });
        up.setDaemon(true);
        up.start();
        byte[] b = new byte[65536];
        int n;
        InputStream po = p.getInputStream();
        while ((n = po.read(b)) >= 0) {
            out.write(b, 0, n);
            out.flush();
        }
        p.destroy();
    }

    @Test
    void handshakeAnswersOfOddShapeAreHandledLikeRealHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Map<String, String> c = new LinkedHashMap<>();
        for (String m : List.of("none", "junk-before", "junk-before-nonl", "junk-two-lines", "hello-no-caps", "hello-empty", "hello-only-prefix",
                "hello-no-trailing-newline", "hello-prefix-upper", "hello-extra-line-first", "hello-no-batch", "between-empty", "between-two",
                "between-no-newline", "between-other-char", "hello-garbage-len", "between-garbage-len", "between-negative-len", "between-first", "hello-two-caps",
                "hello-two-caps-first-empty", "hello-two-caps-second-empty", "junk-non-utf8", "junk-nul", "junk-long-line",
                "junk-over-limit", "hello-negative-len", "hello-caps-no-space", "hello-caps-mid-line", "hello-caps-leading-space",
                "hello-caps-space-before-colon", "hello-crlf", "hello-caps-cr-after-colon")) {
            c.put(m, m);
        }
        String hang = "실제 hg 는 기대한 답이 올 때까지 끝없이 기다림(관찰: 40초 뒤 강제 종료해야 끝남, hg 쪽은 이 시험에서 10초 뒤 실패로 침); 우리는 between 답을 길이 줄과 그 길이만큼의 바이트로 읽고 넘어가거나(받음) 마감에서 끝남";
        Map<String, String> different = Map.of(
                "junk-over-limit", "hg 는 끝없이 건너뛴다; 우리는 답 앞의 글을 합 1 MiB 로 제한(클라이언트 자원 고갈 방지)",
                "hello-no-trailing-newline", hang, "between-empty", hang, "between-two", hang, "between-no-newline", hang,
                "between-other-char", hang,
                "junk-before-nonl", "실제 hg 는 길이 줄에 붙은 잡글(개행 없는 배너)을 건너뛰고 hello 답을 찾음; 우리는 길이 줄이 숫자만이어야 해서 그 줄을 잡글로 보고 hello 답의 길이를 놓쳐 안전하게 실패");
        StringBuilder diffs = new StringBuilder();
        for (Map.Entry<String, String> e : c.entrySet()) {
            Obs h = hgClient(e.getKey(), e.getValue());
            Obs o = ours(e.getKey(), e.getValue());
            System.err.println(e.getKey() + " hg=" + h + " ours=" + o);
            if (!h.equals(o) && !different.containsKey(e.getKey())) {
                diffs.append(e.getKey()).append(" hg=").append(h).append(" ours=").append(o).append('\n');
            }
        }
        assertThat(diffs.toString()).isEmpty();
    }
}
