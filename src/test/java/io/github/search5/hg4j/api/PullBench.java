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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.transport.Credentials;
import io.github.search5.hg4j.transport.SshHostVerification;
import java.nio.file.Path;
import java.util.Set;

/**
 * 규모 측정용 실행 파일(시험이 아님; V12). 별도 JVM 으로 띄워 /usr/bin/time 으로 시간과 최대 RSS 를 잰다.
 * 사용: {@code ssh-serve 작업폴더}(작업폴더/src 가 서버 저장소; 포트, 지문, 키 파일을 한 줄로 찍고 표준 입력이 닫힐 때까지 대기),
 * {@code pull-http URL 대상저장소}, {@code pull-ssh 포트 지문 키파일 대상저장소 경로}.
 */
public final class PullBench {
    private PullBench() {}

    public static void main(String[] a) throws Exception {
        HgEnvironment env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
        switch (a[0]) {
            case "ssh-serve" -> {
                try (RemoteFixtures.SshHg ssh = new RemoteFixtures.SshHg(Path.of(a[1]))) {
                    System.out.println("PORT " + ssh.port + " " + ssh.hostFingerprint + " " + ssh.clientKeyFile);
                    System.out.flush();
                    System.in.readAllBytes();
                }
            }
            case "pull-http" -> {
                long t0 = System.nanoTime();
                try (Hg h = Hg.open(Path.of(a[2]), OpenOptions.defaults().environment(env))) {
                    int n = h.pull().setSource(a[1]).setVerifyReceived(!Boolean.getBoolean("pull.noverify")).call().newNodes().size();
                    System.out.println("pulled " + n + " in " + (System.nanoTime() - t0) / 1_000_000 + " ms");
                }
            }
            case "pull-ssh" -> {
                long t0 = System.nanoTime();
                try (Hg h = Hg.open(Path.of(a[4]), OpenOptions.defaults().environment(env))) {
                    int n = h.pull().setSource("ssh://u@127.0.0.1:" + a[1] + "/" + a[5])
                            .setCredentials(Credentials.sshKey("u", Path.of(a[3]), null,
                                    new SshHostVerification.PinnedFingerprints(Set.of(a[2]))))
                            .call().newNodes().size();
                    System.out.println("pulled " + n + " in " + (System.nanoTime() - t0) / 1_000_000 + " ms");
                }
            }
            default -> throw new IllegalArgumentException(a[0]);
        }
    }
}
