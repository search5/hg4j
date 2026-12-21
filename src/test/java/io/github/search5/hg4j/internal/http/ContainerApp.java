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
 * Test-only servlet that imitates what a host application does. It is the only servlet deployed in the container. Authentication is the application's job, so it reads only the user name from {@code Authorization: Basic}
 * (the password is ignored); user {@code bob} is read-only and a missing name means anonymous. A 401 status carries {@code WWW-Authenticate} so that the client
 * retries. It also counts the exceptions the servlet throws and the number of requests it has handled.
 */
final class ContainerApp extends HttpServlet {
    private static final long serialVersionUID = 1L;

    private final transient HgHttpServer server;
    final transient List<Throwable> failures = Collections.synchronizedList(new ArrayList<>());
    final transient AtomicInteger started = new AtomicInteger();
    final transient AtomicInteger finished = new AtomicInteger();
    /** Number of calls currently inside the servlet and its maximum (calls waiting for a permit are counted too; used by load measurements). */
    final transient AtomicInteger inFlight = new AtomicInteger();
    final transient AtomicInteger peakInFlight = new AtomicInteger();
    /** One permit is released each time a request finishes handling (tests use it to wait for a number of completed requests). */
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
