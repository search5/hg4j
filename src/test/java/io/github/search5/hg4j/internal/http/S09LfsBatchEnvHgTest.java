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

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.HgRecording;
import vectors.Json;

/**
 * Compares LFS batch behavior that the reference scenes do not cover against a real hg (black box, run with
 * {@code hg serve}); the hg answers are replayed from the recording
 * {@code hg-recordings/s09-lfs-batch-env.jsonl.xz} through {@link HgRecording} when hg is not installed. Covered cases:
 * <ul>
 *   <li>An unreadable object file (mode 000): every item is {@code {"code":500,"message":"Permission denied"}} while
 *       the overall status stays 200.
 *   <li>{@code expires_at} when {@code TZ} is not UTC: hg adds 10 minutes to the local time and appends {@code Z}; this
 *       server always writes UTC (intentional difference S09 D-2).
 *   <li>The batch item {@code code} and the object GET status when an unreadable object shares a request with other
 *       objects, when the object path is a directory, and when the object folder cannot be read.
 *   <li>The {@code PUT} status when the object path cannot be written or has an unexpected shape, and that no
 *       temporary file is left behind.
 * </ul>
 */
@Tag("serial")
class S09LfsBatchEnvHgTest {
    private static final String BATCH = "/.git/info/lfs/objects/batch";
    private static final String LFSJSON = "application/vnd.git-lfs+json";
    private static final byte[] A = "hello lfs text file\n".getBytes(StandardCharsets.UTF_8);
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'");

    private static String body(String op) {
        return "{\"operation\":\"" + op + "\",\"objects\":[{\"oid\":\"" + S09Support.oid(A) + "\",\"size\":" + A.length + "}]}";
    }

    private static RawHttp.Response post(int port, String op) throws Exception {
        return RawHttp.send(port, "POST", BATCH, List.<String[]>of(new String[] {"Accept", LFSJSON}, new String[] {"Content-Type", LFSJSON}),
                body(op).getBytes(StandardCharsets.UTF_8));
    }

    /** Serves a repository with a real {@code hg serve} (optionally with a given {@code TZ}); closing it terminates the process by its pid. */
    private static final class HgServe implements AutoCloseable {
        private final Process process;
        final int port;

        HgServe(Path repo, Path home, String tz) throws IOException, InterruptedException {
            ProcessBuilder pb = new ProcessBuilder(io.github.search5.hg4j.api.RemoteFixtures.tethered(List.of("/usr/bin/hg", "serve",
                    "-R", repo.toString(), "-p", "0", "--print-url", "-a", "127.0.0.1")));
            pb.environment().put("HGRCPATH", "/dev/null");
            pb.environment().put("HGPLAIN", "1");
            pb.environment().put("LC_ALL", "C.UTF-8");
            pb.environment().put("HOME", home.toString());
            pb.environment().put("XDG_CACHE_HOME", home.resolve("cache").toString());
            pb.environment().put("TZ", tz);
            process = pb.redirectErrorStream(true).start();
            port = io.github.search5.hg4j.api.RemoteFixtures.printedPort(process);
        }

        @Override
        public void close() {
            io.github.search5.hg4j.api.RemoteFixtures.stopTethered(process);
        }
    }

    private static Map<String, Object> items(RawHttp.Response r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", (long) r.status());
        m.put("objects", Json.map(Json.parse(new String(r.body(), StandardCharsets.UTF_8))).get("objects"));
        return m;
    }

    private static void unreadable(Path file) throws IOException {
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("---------"));
        Assumptions.assumeFalse(Files.isReadable(file), "권한 000 이어도 읽히는 사용자(root)");
    }

    @Test
    void unreadableObjectIsAnItemErrorWithTheOsText() throws Exception {
        HgRecording rec = HgRecording.open("s09-lfs-batch-env", "/usr/bin/hg");
        Assumptions.assumeTrue(rec.hgAvailable() || rec.hasRecordings(), "hg 도 녹화도 없음");
        for (String op : List.of("download", "upload")) {
            try (S09Fx fx = S09Fx.start("lfs", S09Support.LFS_RC)) {
                unreadable(S09Support.objectFile(fx.repo, S09Support.oid(A)));
                Map<String, Object> hg = rec.obtain("unreadable-object-" + op,
                        "S09 repo lfs; chmod 000 objects/" + S09Support.oid(A) + "; hg serve; POST batch " + op + " [A]", () -> {
                            try (HgServe s = new HgServe(fx.repo, fx.work.resolve("home"), "UTC")) {
                                return items(post(s.port, op));
                            }
                        });
                Map<String, Object> ours = items(post(fx.port(), op));
                assertThat(ours).as(op).isEqualTo(hg);
                assertThat(hg.toString()).contains("Permission denied");
            }
        }
        rec.flush(true);
        assertThat(rec.mismatches()).isEmpty();
    }

    /** An unreadable object requested together with other objects, an object path that is a directory, and an unreadable object folder. */
    @Test
    void otherReadFailuresAndTheOtherItemsOfTheSameRequest() throws Exception {
        HgRecording rec = HgRecording.open("s09-lfs-batch-env", "/usr/bin/hg");
        Assumptions.assumeTrue(rec.hgAvailable() || rec.hasRecordings(), "hg 도 녹화도 없음");
        String other = "0".repeat(64);
        String request = "{\"operation\":\"download\",\"objects\":[{\"oid\":\"" + S09Support.oid(A) + "\",\"size\":" + A.length
                + "},{\"oid\":\"" + other + "\",\"size\":1}]}";
        for (String shape : List.of("mode000", "directory", "folder000", "selflink")) {
            try (S09Fx fx = S09Fx.start("lfs", S09Support.LFS_RC)) {
                Path object = S09Support.objectFile(fx.repo, S09Support.oid(A));
                Path folder = java.util.Objects.requireNonNull(object.getParent());
                if (shape.equals("mode000")) {
                    unreadable(object);
                } else if (shape.equals("directory")) {
                    Files.delete(object);
                    Files.createDirectory(object);
                } else if (shape.equals("selflink")) {
                    Files.delete(object);
                    Files.createSymbolicLink(object, object);
                } else {
                    Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("---------"));
                }
                try {
                    Map<String, Object> hg = rec.obtain("mixed-" + shape,
                            "S09 repo lfs; objects/" + S09Support.oid(A) + " " + shape + "; hg serve; POST batch download [A, 0*64]", () -> {
                                try (HgServe s = new HgServe(fx.repo, fx.work.resolve("home"), "UTC")) {
                                    return items(batch(s.port, request));
                                }
                            });
                    // Only the code has to match (S09 L-26): for errors other than permission problems this server emits a generic message
                    assertThat(codes(items(batch(fx.port(), request)))).as(shape).isEqualTo(codes(hg));
                    String url = "/.hg/lfs/objects/" + S09Support.oid(A);
                    Map<String, Object> get = rec.obtain("object-get-" + shape,
                            "S09 repo lfs; objects/" + S09Support.oid(A) + " " + shape + "; hg serve; GET object", () -> {
                                try (HgServe s = new HgServe(fx.repo, fx.work.resolve("home"), "UTC")) {
                                    return Map.<String, Object>of("status",
                                            (long) RawHttp.send(s.port, "GET", url, List.<String[]>of(), new byte[0]).status());
                                }
                            });
                    assertThat((long) RawHttp.send(fx.port(), "GET", url, List.<String[]>of(), new byte[0]).status()).as(shape + " GET")
                            .isEqualTo(((Number) get.get("status")).longValue());
                } finally {
                    if (shape.equals("folder000")) {
                        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwx------"));
                    }
                }
            }
        }
        rec.flush(true);
        assertThat(rec.mismatches()).isEmpty();
    }

    /** The {@code PUT} status when the object path is unwritable or holds something unexpected, and that no temporary file is left behind. */
    @Test
    void putStatusWhenTheObjectPlaceIsUnusable() throws Exception {
        HgRecording rec = HgRecording.open("s09-lfs-batch-env", "/usr/bin/hg");
        Assumptions.assumeTrue(rec.hgAvailable() || rec.hasRecordings(), "hg 도 녹화도 없음");
        String url = "/.hg/lfs/objects/" + S09Support.oid(A);
        for (String shape : List.of("mode000", "directory", "folder000", "selflink", "folderfile")) {
            try (S09Fx fx = S09Fx.start("lfs", S09Support.LFS_RC + "[web]\nallow_push=*\npush_ssl=false\n")) {
                Path object = S09Support.objectFile(fx.repo, S09Support.oid(A));
                Path folder = java.util.Objects.requireNonNull(object.getParent());
                Runnable prepare = () -> {
                    try {
                        Files.deleteIfExists(object);
                        switch (shape) {
                            case "mode000" -> {
                                Files.write(object, A);
                                unreadable(object);
                            }
                            case "directory" -> Files.createDirectory(object);
                            case "selflink" -> Files.createSymbolicLink(object, object);
                            case "folder000" -> Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("---------"));
                            default -> {
                                Files.delete(folder);
                                Files.createFile(folder);
                            }
                        }
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                };
                try {
                    prepare.run();
                    Map<String, Object> hg = rec.obtain("object-put-" + shape,
                            "S09 repo lfs; web.allow_push; objects/" + S09Support.oid(A) + " " + shape + "; hg serve; PUT object", () -> {
                                try (HgServe s = new HgServe(fx.repo, fx.work.resolve("home"), "UTC")) {
                                    return Map.<String, Object>of("status",
                                            (long) RawHttp.send(s.port, "PUT", url, List.<String[]>of(), A).status());
                                }
                            });
                    if (shape.equals("folder000")) {
                        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwx------"));
                    }
                    if (Files.isDirectory(folder)) {
                        prepare.run(); // restore the path that hg altered during the recording
                    }
                    assertThat((long) RawHttp.send(fx.port(), "PUT", url, List.<String[]>of(), A).status()).as(shape)
                            .isEqualTo(((Number) hg.get("status")).longValue());
                } finally {
                    if (shape.equals("folder000")) {
                        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwx------"));
                    }
                }
                if (Files.isDirectory(folder)) {
                    try (var names = Files.list(folder)) {
                        assertThat(names.map(x -> String.valueOf(x.getFileName())).filter(n -> n.startsWith("tmp-")).toList())
                                .as(shape + " 임시 파일").isEmpty();
                    }
                }
            }
        }
        rec.flush(true);
        assertThat(rec.mismatches()).isEmpty();
    }

    /** Summarises an answer as its status plus the (oid, error code) pair of each item. */
    private static String codes(Map<String, Object> answer) {
        StringBuilder sb = new StringBuilder(String.valueOf(((Number) answer.get("status")).longValue()));
        for (Object o : Json.list(answer.get("objects"))) {
            Map<String, Object> item = Json.map(o);
            Object error = item.get("error");
            sb.append(' ').append(item.get("oid")).append(':')
                    .append(error == null ? "-" : String.valueOf(((Number) Json.map(error).get("code")).longValue()));
        }
        return sb.toString();
    }

    private static RawHttp.Response batch(int port, String request) throws Exception {
        return RawHttp.send(port, "POST", BATCH, List.<String[]>of(new String[] {"Accept", LFSJSON}, new String[] {"Content-Type", LFSJSON}),
                request.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void expiresAtIsLocalPlusTenInHgButAlwaysUtcHere() throws Exception {
        HgRecording rec = HgRecording.open("s09-lfs-batch-env", "/usr/bin/hg");
        Assumptions.assumeTrue(rec.hgAvailable() || rec.hasRecordings(), "hg 도 녹화도 없음");
        TimeZone saved = TimeZone.getDefault();
        try {
            for (String zone : List.of("Asia/Seoul", "America/Los_Angeles", "UTC")) {
                try (S09Fx fx = S09Fx.start("lfs", S09Support.LFS_RC)) {
                    Map<String, Object> hg = rec.obtain("expires-local-" + zone,
                            "S09 repo lfs; TZ=" + zone + " hg serve; POST batch download [A]; expires_at 을 그 구역의 지역 시각으로 읽어 지금과의 분 차이",
                            () -> {
                                try (HgServe s = new HgServe(fx.repo, fx.work.resolve("home"), zone)) {
                                    return minutesAhead(post(s.port, "download"), ZoneId.of(zone));
                                }
                            });
                    assertThat(hg.get("endsWithZ")).isEqualTo(true);
                    assertThat(((Number) hg.get("localMinutesAhead")).longValue()).as("hg: 지역 시각 + 10분").isEqualTo(10);
                    TimeZone.setDefault(TimeZone.getTimeZone(zone));
                    RawHttp.Response r = post(fx.port(), "download");
                    String stamp = expires(r);
                    assertThat(stamp).endsWith("Z");
                    long utcAhead = Math.round(ChronoUnit.SECONDS.between(Instant.now(), LocalDateTime.parse(stamp, STAMP).toInstant(java.time.ZoneOffset.UTC)) / 60.0);
                    assertThat(utcAhead).as("이 서버: UTC + 10분(" + zone + ", S09 D-2)").isEqualTo(10);
                } finally {
                    TimeZone.setDefault(saved);
                }
            }
        } finally {
            TimeZone.setDefault(saved);
        }
        rec.flush(true);
        assertThat(rec.mismatches()).isEmpty();
    }

    private static String expires(RawHttp.Response r) {
        Map<String, Object> o = Json.map(Json.list(Json.map(Json.parse(new String(r.body(), StandardCharsets.UTF_8))).get("objects")).get(0));
        return Json.str(Json.map(Json.map(o.get("actions")).get("download")).get("expires_at"));
    }

    /** Reads {@code expires_at} as local time in the given zone and returns how many minutes it lies ahead of the current time, rounded. */
    private static Map<String, Object> minutesAhead(RawHttp.Response r, ZoneId zone) {
        String stamp = expires(r);
        Instant asLocal = LocalDateTime.parse(stamp, STAMP).atZone(zone).toInstant();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("endsWithZ", stamp.endsWith("Z"));
        m.put("localMinutesAhead", Math.round(ChronoUnit.SECONDS.between(Instant.now(), asLocal) / 60.0));
        return m;
    }
}
