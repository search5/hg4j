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
package io.github.search5.hg4j.dockerenv;

import static org.assertj.core.api.Assumptions.assumeThat;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 컨테이너로 만드는 환경 시험의 도구(ENV 묶음). 환경 변수 {@code HG4J_DOCKER_ENV=1} 과 docker 가 있을 때만 돈다. 특권, 추가 capability,
 * 호스트 루트나 홈의 마운트는 쓰지 않는다. 마운트는 이 작업 폴더의 {@code build/docker-env} 아래만이다. 만드는 컨테이너, 볼륨, 이미지의
 * 이름은 {@code hg4j-env-} 로 시작하고 닫을 때 지운다.
 */
public final class DockerEnv {
    private DockerEnv() {}

    public static final String JRE = "eclipse-temurin:21-jre";
    public static final String HG = "/usr/bin/hg";

    public record Run(int code, String out, String err) {
        public String all() {
            return out + err;
        }
    }

    public static void assume() {
        assumeThat("1".equals(System.getenv("HG4J_DOCKER_ENV"))).as("HG4J_DOCKER_ENV=1 이 아님").isTrue();
        assumeThat(Files.isExecutable(Path.of("/usr/bin/docker"))).as("docker 없음").isTrue();
    }

    /** 마운트해도 되는 유일한 곳. */
    public static Path root() throws IOException {
        Path p = Path.of("build/docker-env").toAbsolutePath();
        Files.createDirectories(p);
        return p;
    }

    public static Path workDir(String name) throws IOException {
        return Files.createTempDirectory(root(), name + "-");
    }

    /** 이 도구가 만든 작업 폴더({@link #root()} 아래)만 지운다. 심볼릭 링크는 따라가지 않는다. */
    public static void delete(Path dir) throws IOException {
        if (!dir.toAbsolutePath().normalize().startsWith(root()) || dir.equals(root())) {
            throw new IllegalArgumentException("작업 폴더 밖: " + dir);
        }
        Files.walkFileTree(dir, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path f, BasicFileAttributes a) throws IOException {
                Files.delete(f);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path d, IOException e) throws IOException {
                Files.delete(d);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    public static Run run(int timeoutSeconds, String... cmd) throws IOException, InterruptedException {
        return run(timeoutSeconds, Arrays.asList(cmd));
    }

    public static Run run(int timeoutSeconds, List<String> cmd) throws IOException, InterruptedException {
        Path o = Files.createTempFile("denv-o", ".txt");
        Path e = Files.createTempFile("denv-e", ".txt");
        try {
            Process p = new ProcessBuilder(cmd).redirectInput(ProcessBuilder.Redirect.from(new File("/dev/null")))
                    .redirectOutput(o.toFile()).redirectError(e.toFile()).start();
            boolean done = p.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!done) {
                p.destroyForcibly();
                p.waitFor(10, TimeUnit.SECONDS);
            }
            return new Run(done ? p.exitValue() : -1, new String(Files.readAllBytes(o), StandardCharsets.UTF_8),
                    new String(Files.readAllBytes(e), StandardCharsets.UTF_8) + (done ? "" : "TIMEOUT"));
        } finally {
            Files.deleteIfExists(o);
            Files.deleteIfExists(e);
        }
    }

    public static Run ok(Run r) {
        if (r.code() != 0) {
            throw new IllegalStateException("명령 실패(" + r.code() + "): " + r.out() + r.err());
        }
        return r;
    }

    public static Run docker(String... args) throws IOException, InterruptedException {
        List<String> c = new ArrayList<>(List.of("docker"));
        c.addAll(Arrays.asList(args));
        return run(900, c);
    }

    /** 호스트의 실제 hg(블랙박스, ulimit 4GB, 빈 설정). */
    public static Run hg(Path home, String... args) throws IOException, InterruptedException {
        return hgRc(home, "", args);
    }

    public static Run hgRc(Path home, String hgrcPath, String... args) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>(List.of("env", "-i", "PATH=" + System.getenv("PATH"), "HGRCPATH=" + hgrcPath, "HGPLAIN=1",
                "HGUSER=t", "LC_ALL=C.UTF-8", "HOME=" + home, "bash", "-c", "ulimit -v 4000000; exec \"$@\"", "x", HG));
        cmd.addAll(Arrays.asList(args));
        return run(900, cmd);
    }

    private static String classpath;

    /** 시험 JVM 의 classpath(우리 클래스와 의존 jar)를 {@code build/docker-env/cp} 에 한 번 복사하고 컨테이너 안({@code /cp})의 글을 돌려준다. */
    public static synchronized String classpath() throws IOException {
        if (classpath != null) {
            return classpath;
        }
        Path cp = root().resolve("cp");
        Files.createDirectories(cp);
        StringBuilder sb = new StringBuilder();
        int i = 0;
        for (String e : System.getProperty("java.class.path").split(File.pathSeparator)) {
            Path src = Path.of(e);
            if (!Files.exists(src)) {
                continue;
            }
            String name = (i++) + (Files.isDirectory(src) ? "" : ".jar");
            copy(src, cp.resolve(name));
            sb.append(sb.isEmpty() ? "" : ":").append("/cp/").append(name);
        }
        classpath = sb.toString();
        return classpath;
    }

    private static void copy(Path from, Path to) throws IOException {
        if (!Files.isDirectory(from)) {
            Files.copy(from, to, StandardCopyOption.REPLACE_EXISTING);
            return;
        }
        Files.walkFileTree(from, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes a) throws IOException {
                Files.createDirectories(to.resolve(from.relativize(d)));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path f, BasicFileAttributes a) throws IOException {
                Files.copy(f, to.resolve(from.relativize(f)), StandardCopyOption.REPLACE_EXISTING);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /** 배경에서 도는 컨테이너 하나. */
    public static final class Box implements AutoCloseable {
        public final String name = "hg4j-env-" + Long.toHexString(System.nanoTime());

        /** {@code options} 는 {@code docker run} 의 추가 인자, {@code command} 는 컨테이너 명령(비면 {@code sleep 3600}). */
        public Box(String image, List<String> options, String... command) throws IOException, InterruptedException {
            List<String> c = new ArrayList<>(List.of("docker", "run", "-d", "--name", name));
            c.addAll(options);
            c.add(image);
            c.addAll(command.length == 0 ? List.of("sleep", "3600") : Arrays.asList(command));
            ok(run(900, c));
        }

        public Run exec(String user, String script) throws IOException, InterruptedException {
            List<String> c = new ArrayList<>(List.of("docker", "exec"));
            if (user != null) {
                c.addAll(List.of("-u", user));
            }
            c.addAll(List.of(name, "sh", "-c", script));
            return run(900, c);
        }

        public String sh(String script) throws IOException, InterruptedException {
            return ok(exec(null, script)).out();
        }

        public String ip() throws IOException, InterruptedException {
            return ok(docker("inspect", "-f", "{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}", name)).out().strip();
        }

        public String logs() throws IOException, InterruptedException {
            return docker("logs", name).all();
        }

        /** 로그에 {@code text} 가 나올 때까지(최대 60초) 기다린다. */
        public void await(String text) throws IOException, InterruptedException {
            for (int i = 0; i < 300; i++) {
                if (logs().contains(text)) {
                    return;
                }
                Thread.sleep(200);
            }
            throw new IllegalStateException("컨테이너에서 '" + text + "' 가 안 나옴: " + logs());
        }

        @Override
        public void close() {
            try {
                docker("rm", "-f", "-v", name);
            } catch (IOException | InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** 컨테이너 안에서 {@link EnvProbe} 를 돌릴 때의 {@code docker run} 인자(classpath 는 읽기 전용). */
    public static List<String> cpMount() throws IOException {
        classpath();
        return List.of("-v", root().resolve("cp") + ":/cp:ro");
    }

    public static String probe(String args) throws IOException {
        return "java -Xmx256m -Djava.io.tmpdir=/tmp -cp " + classpath() + " " + EnvProbe.class.getName() + " " + args;
    }
}
