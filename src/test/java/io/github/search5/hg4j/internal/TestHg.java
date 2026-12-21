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
package io.github.search5.hg4j.internal;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** 실제 hg 를 블랙박스로 실행하는 시험 도구(저장소 만들기, 커밋, 읽기, verify 등 모든 명령; 메모리 4GB 제한, 한 번에 하나). */
public final class TestHg {
    private TestHg() {}

    public record Out(int rc, String out) {}

    public static boolean available() {
        return Files.isExecutable(Path.of("/usr/bin/hg"));
    }

    public static final String RUST = System.getProperty("user.home") + "/.cache/hg4j/hg-rust-7.2.4/bin/hg";

    public static Out run(Path cwd, String... args) throws IOException, InterruptedException {
        return runWith("/usr/bin/hg", cwd, args);
    }

    public static boolean rustAvailable() {
        return Files.isExecutable(Path.of(RUST));
    }

    public static Out runWith(String hg, Path cwd, String... args) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>(List.of("bash", "-c", "ulimit -v 4000000; exec \"$0\" \"$@\"", hg));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(cwd.toFile()).redirectErrorStream(true);
        pb.environment().put("HGRCPATH", "/dev/null");
        pb.environment().put("HGPLAIN", "1");
        pb.environment().put("LC_ALL", "C");
        pb.environment().put("HGUSER", "tester <t@example.org>");
        Process p = pb.start();
        byte[] o = p.getInputStream().readAllBytes();
        if (!p.waitFor(120, TimeUnit.SECONDS)) {
            p.destroyForcibly();
        }
        return new Out(p.exitValue(), new String(o, StandardCharsets.UTF_8));
    }

    public record Bytes(int rc, byte[] out) {}

    /** 표준 출력을 바이트 그대로 받는다(오류 출력은 버린다). {@code debugnodemap --dump-new} 처럼 이진 출력용. */
    public static Bytes runBinary(String hg, Path cwd, String... args) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>(List.of("bash", "-c", "ulimit -v 4000000; exec \"$0\" \"$@\" 2>/dev/null", hg));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(cwd.toFile());
        pb.environment().put("HGRCPATH", "/dev/null");
        pb.environment().put("HGPLAIN", "1");
        pb.environment().put("LC_ALL", "C");
        pb.environment().put("HGUSER", "tester <t@example.org>");
        Process p = pb.start();
        byte[] o = p.getInputStream().readAllBytes();
        if (!p.waitFor(120, TimeUnit.SECONDS)) {
            p.destroyForcibly();
        }
        return new Bytes(p.exitValue(), o);
    }
}
