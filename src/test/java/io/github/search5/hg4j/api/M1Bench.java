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

import io.github.search5.hg4j.HgCursor;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.internal.http.MiniContainer;
import io.github.search5.hg4j.model.BundleResult;
import io.github.search5.hg4j.model.Changeset;
import io.github.search5.hg4j.model.FileDiff;
import io.github.search5.hg4j.model.FileStatus;
import io.github.search5.hg4j.model.ManifestEntry;
import io.github.search5.hg4j.model.TreeEntry;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.transport.BundleSpec;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Executable (not a test) for measuring reads, bundle and server scale. Launch it in a separate JVM and measure time and peak RSS with /usr/bin/time.
 * Usage: {@code M1Bench MODE REPO [ARGS...]}. Modes: tip, log-n COUNT, log-all, branches, manifest REV, tree REV, cat REV PATH,
 * status FROM TO, diff FROM TO [PATH], bundle OUTPUT_FILE, serve (prints the port on one line and waits until standard input is closed). It prints one summary line.
 */
public final class M1Bench {
    private M1Bench() {}

    private static RevisionSelector rev(String s) {
        return new RevisionSelector.Rev(Long.parseLong(s));
    }

    public static void main(String[] a) throws Exception {
        long t0 = System.nanoTime();
        String summary;
        int repeat = Integer.getInteger("m1.repeat", 0);
        try (Hg hg = Hg.open(Path.of(a[1]))) {
            summary = work(hg, a);
            if (summary == null) {
                return;
            }
            // repeat in the same JVM (warm measurement): the first run (cold JVM) is reported as cold_ms, the repeated runs as warm_ms
            if (repeat > 0) {
                System.out.println(summary + " cold_ms=" + (System.nanoTime() - t0) / 1_000_000);
                StringBuilder ms = new StringBuilder();
                for (int i = 0; i < repeat; i++) {
                    long t1 = System.nanoTime();
                    work(hg, a);
                    ms.append(ms.length() == 0 ? "" : ",").append((System.nanoTime() - t1) / 1_000_000);
                }
                System.out.println("warm_ms=" + ms);
                return;
            }
        }
        System.out.println(summary + " elapsed_ms=" + (System.nanoTime() - t0) / 1_000_000);
        if (System.getenv("M1_KEEP") != null) {
            Files.writeString(Path.of(System.getenv("M1_KEEP")), summary + "\n", java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        }
    }

    private static String work(Hg hg, String[] a) throws Exception {
        String summary;
            switch (a[0]) {
                case "tip" -> summary = "tip=" + hg.tip().call().toHex();
                case "log-n" -> {
                    long n = 0;
                    long files = 0;
                    try (HgCursor<Changeset> c = hg.log().setStart(hg.tip().call()).setMaxCount(Integer.parseInt(a[2])).call()) {
                        for (Changeset cs : c) {
                            n++;
                            files += cs.files().size();
                            cs.description();
                        }
                    }
                    summary = "changesets=" + n + " files=" + files;
                }
                case "log-all" -> {
                    long n = 0;
                    long files = 0;
                    try (HgCursor<Changeset> c = hg.log().setStart(hg.tip().call()).call()) {
                        for (Changeset cs : c) {
                            n++;
                            files += cs.files().size();
                        }
                    }
                    summary = "changesets=" + n + " files=" + files;
                }
                case "branches" -> summary = "branches=" + hg.branches().call().size();
                case "manifest" -> {
                    long n = 0;
                    try (HgCursor<ManifestEntry> c = hg.manifest().setRevision(rev(a[2])).call()) {
                        for (ManifestEntry e : c) {
                            n += e.path().length() > 0 ? 1 : 0;
                        }
                    }
                    summary = "entries=" + n;
                }
                case "tree" -> {
                    long n = 0;
                    try (HgCursor<TreeEntry> c = hg.tree().setRevision(rev(a[2])).setUnlimitedDepth().call()) {
                        for (TreeEntry e : c) {
                            n += e != null ? 1 : 0;
                        }
                    }
                    summary = "entries=" + n;
                }
                case "cat" -> {
                    long n = hg.cat().setRevision(rev(a[2])).setPath(a[3]).copyTo(OutputStream.nullOutputStream());
                    summary = "bytes=" + n;
                }
                case "cat-array" -> summary = "bytes=" + hg.cat().setRevision(rev(a[2])).setPath(a[3]).call().length;
                case "status" -> {
                    long n = 0;
                    long copies = 0;
                    try (HgCursor<FileStatus> c = hg.status().setFrom(rev(a[2])).setTo(rev(a[3])).call()) {
                        for (FileStatus s : c) {
                            n += s != null ? 1 : 0;
                            copies += s != null && s.copySource() != null ? 1 : 0;
                        }
                    }
                    summary = "files=" + n + " copies=" + copies;
                }
                case "diff" -> {
                    var cmd = hg.diff().setFrom(rev(a[2])).setTo(rev(a[3]));
                    if (a.length > 4) {
                        cmd.setPaths(List.of(a[4]));
                    }
                    long files = 0;
                    long bytes = 0;
                    var counter = new OutputStream() {
                        long n;

                        @Override
                        public void write(int b) {
                            n++;
                        }

                        @Override
                        public void write(byte[] b, int off, int len) {
                            n += len;
                        }
                    };
                    try (var s = cmd.call()) {
                        for (FileDiff d : s) {
                            files++;
                            d.writeText(counter);
                        }
                        bytes = counter.n;
                        summary = "files=" + files + " bytes=" + bytes + " added=" + s.summary().added() + " removed=" + s.summary().removed();
                    }
                }
                case "bundle" -> {
                    BundleResult r = hg.bundle().setOutput(Path.of(a[2])).setSpec(BundleSpec.parse("none-v1")).setAll(true).call();
                    summary = "written=" + r.written() + " changesets=" + r.changesetCount() + " bytes=" + r.sizeBytes();
                }
                case "serve" -> {
                    HgServerPolicy policy = HgServerPolicy.builder().build();
                    try (MiniContainer c = new MiniContainer((req, res) -> HgHttpServer.builder(hg, policy).enforceWebPermissions(false)
                            .remoteUser(r -> "").readOnlyResolver(r -> true).build().service(req, res))) {
                        System.out.println("PORT " + c.port());
                        System.out.flush();
                        System.in.readAllBytes();
                    }
                    return null;
                }
                default -> throw new IllegalArgumentException(a[0]);
            }
        return summary;
    }
}
