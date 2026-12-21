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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.LfsServing;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import vectors.SafeFiles;
import vectors.Vectors;

/** 시험 전용: 저장소 하나를 편 폴더, 열린 {@code Hg}, 응용 서블릿, 컨테이너를 한 묶음으로 열고 닫는다. */
final class ContainerFx implements AutoCloseable {
    /** 컨테이너를 만드는 쪽(Tomcat, Jetty). */
    interface Maker {
        ContainerHost make(ContainerApp app, Path baseDir, int headerLimit) throws Exception;
    }

    final Path dir;
    final Path repo;
    final Hg hg;
    final ContainerApp app;
    final ContainerHost host;

    private ContainerFx(Path dir, Path repo, Hg hg, ContainerApp app, ContainerHost host) {
        this.dir = dir;
        this.repo = repo;
        this.hg = hg;
        this.app = app;
        this.host = host;
    }

    int port() {
        return host.port();
    }

    String url() {
        return "http://127.0.0.1:" + port() + "/";
    }

    String url(String user) {
        return "http://" + user + ":pw@127.0.0.1:" + port() + "/";
    }

    /** 정답 저장소 {@code W1-linear}(개정 5개)로 연다. {@code limits} 가 null 이면 기본 한도. */
    static ContainerFx linear(Maker maker, HgLimits limits, int headerLimit) throws Exception {
        Path repo = S06Scenes.unpack(Map.of("repo", "W1-linear", "hgrc", ServerFixture.BASE_RC), S06Scenes.repos());
        return open(maker, repo, limits, headerLimit, LfsServing.FOLLOW_CONFIG);
    }

    /** S09 정답 저장소 {@code lfs}(LFS 확장이 켜진 저장소)로 연다. */
    static ContainerFx lfs(Maker maker) throws Exception {
        return lfs(maker, null);
    }

    static ContainerFx lfs(Maker maker, HgLimits limits) throws Exception {
        Path work = SafeFiles.newTempDir("cont-lfs-");
        try {
            Path copy = Vectors.bundle("S09", "repos.tar.xz").freshCopy("lfs");
            Path repo = work.resolve("r");
            Files.move(copy.resolve("lfs"), repo);
            Files.writeString(repo.resolve(".hg/hgrc"), S09Support.LFS_RC.replace("{usercache}", work.resolve("usercache").toString()),
                    StandardCharsets.UTF_8);
            return open(maker, repo, limits, 0, LfsServing.ENABLED);
        } catch (Exception | Error e) {
            SafeFiles.deleteTree(work);
            throw e;
        }
    }

    /** 개정이 없는 빈 저장소(push 를 받는 쪽). */
    static ContainerFx empty(Maker maker) throws Exception {
        Path work = SafeFiles.newTempDir("cont-empty-");
        try {
            Path repo = work.resolve("r");
            run(S06Scenes.hg(S06Scenes.HG, work, work, List.of("init", repo.toString(), "--config", "format.use-persistent-nodemap=false"), 120), "init");
            Files.writeString(repo.resolve(".hg/hgrc"), ServerFixture.BASE_RC, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            return open(maker, repo, null, 0, LfsServing.FOLLOW_CONFIG);
        } catch (Exception | Error e) {
            SafeFiles.deleteTree(work);
            throw e;
        }
    }

    /** 무작위 내용의 {@code mib} MiB 파일 하나가 든 저장소(압축이 안 되어 응답이 입력만큼 크다). */
    static ContainerFx big(Maker maker, HgLimits limits, int mib) throws Exception {
        return big(maker, limits, mib, false);
    }

    /** {@code pattern} 이면 줄이 되풀이되는 파일(압축이 잘 됨), 아니면 무작위. */
    static ContainerFx big(Maker maker, HgLimits limits, int mib, boolean pattern) throws Exception {
        Path work = SafeFiles.newTempDir("cont-big-");
        try {
            Path repo = work.resolve("r");
            bigRepo(repo, work, mib, pattern);
            return open(maker, repo, limits, 0, LfsServing.FOLLOW_CONFIG);
        } catch (Exception | Error e) {
            SafeFiles.deleteTree(work);
            throw e;
        }
    }

    /**
     * 큰 파일이 든 저장소 폴더를 만든다. {@code pattern} 이면 줄이 되풀이되는 파일(압축이 잘 됨, 빨리 만듦), 아니면 무작위.
     */
    static void bigRepo(Path repo, Path work, int mib, boolean pattern) throws Exception {
        run(S06Scenes.hg(S06Scenes.HG, work, work, List.of("init", repo.toString(), "--config", "format.use-persistent-nodemap=false"), 120), "init");
        Path big = repo.resolve("big");
        Random rnd = new Random(7);
        byte[] chunk = new byte[1 << 20];
        try (OutputStream o = new BufferedOutputStream(Files.newOutputStream(big), 1 << 16)) {
            for (int i = 0; i < mib; i++) {
                if (pattern) {
                    StringBuilder sb = new StringBuilder(1 << 20);
                    for (int l = 0; l < 32768; l++) {
                        sb.append(String.format("%08d abcdefghijklmnopqrstuv\n", (long) i * 32768 + l));
                    }
                    o.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
                } else {
                    rnd.nextBytes(chunk);
                    o.write(chunk);
                }
            }
        }
        run(S06Scenes.hg(S06Scenes.HG, work, repo, List.of("-R", repo.toString(), "ci", "-qAm", "big", "-d", "0 0"), 900), "commit");
        Files.writeString(repo.resolve(".hg/hgrc"), ServerFixture.BASE_RC, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        Files.delete(big);
    }

    static void run(S06Scenes.Run r, String what) {
        if (r.code() != 0) {
            throw new AssertionError(what + " 실패: " + r.out() + r.err());
        }
    }

    static ContainerFx open(Maker maker, Path repo, HgLimits limits, int headerLimit, LfsServing lfs) throws Exception {
        Path dir = repo.getParent();
        Hg hg = null;
        try {
            OpenOptions o = OpenOptions.defaults();
            if (limits != null) {
                o = o.environment(HgEnvironment.builder().limits(limits).build());
            }
            hg = Hg.open(repo, o);
            ContainerApp app = new ContainerApp(hg, HgServerPolicy.defaults(), lfs);
            Path base = Files.createDirectories(dir.resolve("container"));
            ContainerHost host = maker.make(app, base, headerLimit);
            return new ContainerFx(dir, repo, hg, app, host);
        } catch (Exception | Error e) {
            if (hg != null) {
                hg.close();
            }
            SafeFiles.deleteTree(dir);
            throw e;
        }
    }

    @Override
    public void close() throws IOException {
        try {
            host.close();
        } finally {
            try {
                hg.close();
            } finally {
                SafeFiles.deleteTree(dir);
            }
        }
    }

    /** 실제 hg 클라이언트 실행(디버그와 역추적, 지속 nodemap 끔). */
    static S06Scenes.Run hg(String binary, Path dir, Path cwd, String... args) throws Exception {
        List<String> a = new ArrayList<>(List.of("--debug", "--traceback", "--config", "format.use-persistent-nodemap=false", "--config",
                "storage.revlog.persistent-nodemap.slow-path=allow"));
        a.addAll(List.of(args));
        return S06Scenes.hg(binary, dir, cwd, a, 300);
    }

    /** 응용 서블릿이 처리를 마친 횟수가 {@code n} 에 닿기를 기다린다(세마포어, 제한 시간 안에). */
    boolean awaitFinished(int n, long millis) throws InterruptedException {
        return app.finishedSignal.tryAcquire(n, millis, java.util.concurrent.TimeUnit.MILLISECONDS);
    }
}
