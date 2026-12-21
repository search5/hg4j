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
package io.github.search5.hg4j.internal.http;

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.LfsServing;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 시험 전용: 응용(yona)이 하는 일을 흉내 낸 서블릿. 컨테이너에는 이것 하나만 올린다. 인증은 응용 몫이므로 {@code Authorization: Basic}
 * 의 사용자 이름만 읽고(비밀번호는 보지 않음) 사용자 {@code bob} 은 읽기 전용, 이름이 없으면 익명이다. 상태 401 에는 클라이언트가
 * 다시 시도하도록 {@code WWW-Authenticate} 를 붙인다. 서블릿이 던진 예외와 처리 횟수를 센다.
 */
final class ContainerApp extends HttpServlet {
    private static final long serialVersionUID = 1L;

    private final transient HgHttpServer server;
    final transient List<Throwable> failures = Collections.synchronizedList(new ArrayList<>());
    final transient AtomicInteger started = new AtomicInteger();
    final transient AtomicInteger finished = new AtomicInteger();
    /** 서블릿 안에 동시에 들어 있는 호출 수와 그 최댓값(허가 대기 중인 것도 센다; 부하 측정이 쓴다). */
    final transient AtomicInteger inFlight = new AtomicInteger();
    final transient AtomicInteger peakInFlight = new AtomicInteger();
    /** 처리를 마칠 때마다 허가 하나가 늘어난다(시험이 마친 횟수를 기다리는 데 쓴다). */
    final transient java.util.concurrent.Semaphore finishedSignal = new java.util.concurrent.Semaphore(0);
    final transient List<String> seenHosts = Collections.synchronizedList(new ArrayList<>());

    ContainerApp(Hg hg, HgServerPolicy policy, LfsServing lfs) {
        this.server = HgHttpServer.builder(hg, policy).remoteUser(ContainerApp::user)
                .readOnlyResolver((HttpServletRequest r) -> "bob".equals(user(r))).lfsServing(lfs).build();
    }

    static String user(HttpServletRequest r) {
        String h = r.getHeader("Authorization");
        if (h == null || !h.regionMatches(true, 0, "Basic ", 0, 6)) {
            return null;
        }
        try {
            String s = new String(Base64.getDecoder().decode(h.substring(6).trim()), StandardCharsets.UTF_8);
            int i = s.indexOf(':');
            return i < 0 ? s : s.substring(0, i);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    @Override
    protected void service(HttpServletRequest request, HttpServletResponse response) throws IOException {
        started.incrementAndGet();
        peakInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
        seenHosts.add(String.valueOf(request.getHeader("Host")));
        HttpServletResponse wrapped = new HttpServletResponseWrapper(response) {
            @Override
            public void setStatus(int sc) {
                challenge(sc);
                super.setStatus(sc);
            }

            @Override
            public void sendError(int sc) throws IOException {
                challenge(sc);
                super.sendError(sc);
            }

            @Override
            public void sendError(int sc, String msg) throws IOException {
                challenge(sc);
                super.sendError(sc, msg);
            }

            private void challenge(int sc) {
                if (sc == 401) {
                    setHeader("WWW-Authenticate", "Basic realm=\"hg\"");
                }
            }
        };
        try {
            server.service(request, wrapped);
        } catch (IOException | RuntimeException | Error e) {
            failures.add(e);
            throw e;
        } finally {
            inFlight.decrementAndGet();
            finished.incrementAndGet();
            finishedSignal.release();
        }
    }
}
