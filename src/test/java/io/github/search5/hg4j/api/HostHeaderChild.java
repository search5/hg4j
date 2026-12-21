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

import com.sun.net.httpserver.HttpServer;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 별도 JVM 에서 도는 시험 본체({@link HostHeaderPropertyTest}): 가짜 HTTP 서버가 받은 {@code Host} 머리를 적고, 이름 있는 평문 http 원본에
 * pull 한 뒤 표준 출력에 {@code HOST=<값>} 과 {@code PORT=<포트>} 를 쓴다. JDK {@code HttpClient} 가 속성을 클래스 초기화 때 읽으므로 속성은
 * JVM 시작 옵션으로만 정할 수 있다.
 */
public final class HostHeaderChild {
    private HostHeaderChild() {}

    public static void main(String[] args) throws Exception {
        Path work = Files.createTempDirectory(Path.of(args[0]), "hostchild");
        List<String> hosts = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", h -> {
            hosts.add(String.valueOf(h.getRequestHeaders().getFirst("Host")));
            h.getRequestBody().readAllBytes();
            h.sendResponseHeaders(404, -1);
            h.close();
        });
        server.start();
        int port = server.getAddress().getPort();
        try {
            HgEnvironment env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.0/8").build()).build();
            try (Hg dst = Hg.init().setDirectory(work.resolve("dst")).setOptions(OpenOptions.defaults().environment(env)).call()) {
                try {
                    dst.pull().setSource("http://" + args[1] + ":" + port + "/").call();
                } catch (Exception expected) {
                    // 가짜 서버는 모든 요청에 404 로 답한다: 받은 머리만 본다
                }
                if (args.length > 2) {
                    // 늦은 설정: 첫 요청으로 JDK 가 속성을 읽은 뒤에 켠다
                    System.setProperty("jdk.httpclient.allowRestrictedHeaders", "host");
                    try {
                        dst.pull().setSource("http://" + args[1] + ":" + port + "/").call();
                    } catch (Exception expected) {
                        // 위와 같다
                    }
                }
            }
        } finally {
            server.stop(0);
        }
        System.out.println("PORT=" + port);
        for (String h : hosts) {
            System.out.println("HOST=" + h);
        }
    }
}
