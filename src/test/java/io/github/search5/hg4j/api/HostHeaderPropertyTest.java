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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * When connecting to a named plain-http source, the {@code Host} header is sent as the name (as {@code name:port} for a non-default port) if the JVM option
 * {@code -Djdk.httpclient.allowRestrictedHeaders=host} is on; if it is off, the vetted IP becomes the {@code Host} (a limitation stated in the user guide).
 * The JDK {@code HttpClient} reads the property when its class is initialized, so each property setting runs in a separate JVM.
 */
@Tag("serial")
class HostHeaderPropertyTest {
    private record Seen(int port, List<String> hosts) {}

    private static Seen run(Path work, String property, String name, String... more) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx256m",
                "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-XX:-UsePerfData", "-Dfile.encoding=UTF-8",
                "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir")));
        if (property != null) {
            cmd.add("-Djdk.httpclient.allowRestrictedHeaders=" + property);
        }
        Path ext = work.resolve("ext");
        Files.createDirectories(ext.resolve("META-INF/services"));
        Files.writeString(ext.resolve("META-INF/services/java.net.spi.InetAddressResolverProvider"), HostHeaderResolver.class.getName() + "\n");
        cmd.addAll(List.of("-cp", ext + java.io.File.pathSeparator + System.getProperty("java.class.path"), HostHeaderChild.class.getName(), work.toString(), name));
        cmd.addAll(List.of(more));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertThat(p.waitFor(120, TimeUnit.SECONDS)).isTrue();
        int port = -1;
        List<String> hosts = new ArrayList<>();
        for (String line : out.split("\n")) {
            if (line.startsWith("PORT=")) {
                port = Integer.parseInt(line.substring(5).strip());
            } else if (line.startsWith("HOST=")) {
                hosts.add(line.substring(5).strip());
            }
        }
        assertThat(port).as(out).isPositive();
        return new Seen(port, hosts);
    }

    @Test
    void theHostHeaderCarriesTheNameOnlyWhenTheApplicationAllowedItAndOtherwiseTheCheckedIp() throws Exception {
        Path work = SafeFiles.newTempDir("hosthdr");
        try {
            Seen off = run(work, null, "vhost.test");
            assertThat(off.hosts()).as("속성이 꺼져 있으면 검사한 IP(안내문의 한계)").isNotEmpty().allSatisfy(h -> assertThat(h).isEqualTo("127.0.0.1:" + off.port()));
            Seen on = run(work, "host", "vhost.test");
            assertThat(on.hosts()).as("속성이 켜져 있으면 이름과 포트").isNotEmpty().allSatisfy(h -> assertThat(h).isEqualTo("vhost.test:" + on.port()));
            Seen mixed = run(work, "Connection,HOST", "vhost.test");
            assertThat(mixed.hosts()).as("쉼표 목록과 대소문자").isNotEmpty().allSatisfy(h -> assertThat(h).isEqualTo("vhost.test:" + mixed.port()));
            Seen other = run(work, "connection", "vhost.test");
            assertThat(other.hosts()).as("다른 머리만 허용하면 Host 는 IP").isNotEmpty().allSatisfy(h -> assertThat(h).isEqualTo("127.0.0.1:" + other.port()));
            Seen literal = run(work, "host", "127.0.0.1");
            assertThat(literal.hosts()).as("IP 글 원본은 그대로").isNotEmpty().allSatisfy(h -> assertThat(h).isEqualTo("127.0.0.1:" + literal.port()));
            Seen late = run(work, null, "vhost.test", "late");
            assertThat(late.hosts()).as("JDK 가 읽은 뒤에 켜면 막힌 채라 두 pull 모두 요청은 가고 Host 는 IP").hasSizeGreaterThanOrEqualTo(2)
                    .allSatisfy(h -> assertThat(h).isEqualTo("127.0.0.1:" + late.port()));
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
