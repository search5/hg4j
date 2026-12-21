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
package io.github.search5.hg4j.internal.remote;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.TestHg;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * 읽기 규칙 후보 R3b2-02(S08 3절 R-12, R-13, R-13a, R-25): ssh 주소의 모양(host 가 빔, user 가 빔, 주소 안의 비밀번호, IPv6 대괄호,
 * 끝에 {@code :} 만 있고 port 가 빔, port 0 이나 65536, 퍼센트 인코딩된 {@code @}, 경로의 퍼센트 인코딩과 공백)을 실제 hg 7.2 가 가짜
 * {@code ssh}(받은 인자를 기록하고 바로 끝나는 스크립트)에 넘기는 사용자와 host, port, 원격 경로와 견준다. hg 가 ssh 를 부르지
 * 않고 거절하면 우리도 거절해야 한다. 우리가 hg 보다 엄격하거나 다르게 가기로 한 모양은 {@link #DIFFERENT} 에 이유와 함께 적는다.
 */
class SshUrlShapesHgTest {
    /** 우리가 다르게 가는 모양(S08 R-13a 의 더 엄격한 규칙 또는 정규화). hg 는 값을 그대로 ssh 에 넘긴다. */
    private static final Map<String, String> DIFFERENT = Map.ofEntries(
            Map.entry("ssh://@h/x", "빈 user 거절(R-13a)"), Map.entry("ssh://[::1]/x", "대괄호 없이 host 로 줌(같은 주소)"),
            Map.entry("ssh://[::1]:2222/x", "대괄호 없이 host 로 줌(같은 주소)"), Map.entry("ssh://h:/x", "빈 port 거절(R-13a)"),
            Map.entry("ssh://h:0/x", "port 는 1~65535(R-13a)"), Map.entry("ssh://h:65536/x", "port 는 1~65535(R-13a)"),
            Map.entry("ssh://h:2222:3333/x", "대괄호 밖의 : 둘은 거절(R-13c)"),
            Map.entry("ssh://h/x?q=1", "질의가 든 경로 거절"), Map.entry("ssh://H/x", "host 소문자화(같은 이름)"),
            Map.entry("ssh://h:abc/x", "port 는 10진수(R-13a)"), Map.entry("ssh://h:+22/x", "port 는 10진수(R-13a)"),
            Map.entry("ssh://h:022/x", "port 선행 0 은 10진수로 정규화"));

    private static final String[] URLS = {"ssh://h/x", "ssh://u@h/x", "ssh://h:2222/x", "ssh://u@h:2222/x", "ssh:///x", "ssh://@h/x",
            "ssh://u:pw@h/x", "ssh://:pw@h/x", "ssh://u:@h/x", "ssh://[::1]/x", "ssh://[::1]:2222/x", "ssh://h:/x", "ssh://h:0/x",
            "ssh://h:65536/x", "ssh://h:22/x", "ssh://u%40x@h/x", "ssh://h/", "ssh://h", "ssh://h//abs", "ssh://h/%20a", "ssh://h/a%2Fb",
            "ssh://h/a b", "ssh://h/~u/x", "ssh://h/x?q=1", "ssh://h/x#frag", "ssh://H/x", "ssh://h:abc/x", "ssh://h:+22/x", "ssh://h:022/x",
            "ssh://h/..", "ssh://h/%2e%2e/x", "ssh://u@@h/x", "ssh://u@h@h2/x", "ssh://h:2222:3333/x", "ssh://h/x/", "ssh://h//"};

    private record Seen(String hostArg, String port, String remoteCommand) {}

    private static Seen parseLog(byte[] log) {
        if (log.length == 0) {
            return null;
        }
        String[] a = new String(log, StandardCharsets.ISO_8859_1).split("\0", -1);
        List<String> l = new ArrayList<>(List.of(a));
        if (!l.isEmpty() && l.get(l.size() - 1).isEmpty()) {
            l.remove(l.size() - 1);
        }
        String port = "22";
        String host = null;
        int i = 0;
        while (i < l.size()) {
            String s = l.get(i);
            if (s.equals("-p")) {
                port = l.get(i + 1);
                i += 2;
            } else if (s.startsWith("-") && host == null) {
                i++;
            } else if (host == null) {
                host = s;
                i++;
            } else {
                break;
            }
        }
        String cmd = i < l.size() ? String.join(" ", l.subList(i, l.size())) : "";
        return new Seen(host, port, cmd);
    }

    /** S08 R-13b: 비밀번호가 든 주소는 거절하고, 오류 글과 원인 사슬 어디에도 비밀번호를 싣지 않는다. */
    @Test
    void passwordInSshAddressIsRefusedWithoutEchoingIt() {
        for (String url : new String[] {"ssh://u:s3cretWord@h/x", "ssh://:s3cretWord@h/x", "ssh://u:s3cretWord@h:22/x"}) {
            Throwable t = org.assertj.core.api.Assertions.catchThrowable(() -> RemoteUrl.parse(url));
            assertThat(t).as(url).isInstanceOf(RemoteException.class);
            for (Throwable c = t; c != null; c = c.getCause()) {
                assertThat(String.valueOf(c.getMessage())).as(url).doesNotContain("s3cretWord");
            }
        }
    }

    @Test
    void sshAddressShapesReachSshLikeRealHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("sshurl-");
        try {
            Path fake = dir.resolve("fakessh");
            Path log = dir.resolve("ssh.log");
            Files.writeString(fake, "#!/bin/sh\nfor a in \"$@\"; do printf '%s\\0' \"$a\" >> '" + log + "'; done\nexit 1\n");
            assertThat(fake.toFile().setExecutable(true)).isTrue();
            Path repo = dir.resolve("r");
            assertThat(TestHg.run(dir, "init", repo.toString()).rc()).isZero();
            StringBuilder diffs = new StringBuilder();
            for (String url : URLS) {
                Files.deleteIfExists(log);
                TestHg.run(repo, "-R", repo.toString(), "pull", "-e", fake.toString(), url);
                Seen h = Files.exists(log) ? parseLog(Files.readAllBytes(log)) : null;
                Seen o = null;
                try {
                    RemoteUrl u = RemoteUrl.parse(url);
                    String ha = (u.user() == null ? "" : u.user() + "@") + u.host();
                    o = new Seen(ha, Integer.toString(u.port()), u.path());
                } catch (RemoteException e) {
                    o = null;
                }
                if (DIFFERENT.containsKey(url)) {
                    continue;
                }
                if ((h == null) != (o == null)) {
                    diffs.append(url).append(" hg=").append(h).append(" ours=").append(o).append('\n');
                } else if (h != null) {
                    boolean same = h.hostArg().equals(o.hostArg()) && h.port().equals(o.port())
                            && h.remoteCommand().contains(o.remoteCommand());
                    if (!same) {
                        diffs.append(url).append(" hg=").append(h).append(" ours=").append(o).append('\n');
                    }
                }
            }
            assertThat(diffs.toString()).isEmpty();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
