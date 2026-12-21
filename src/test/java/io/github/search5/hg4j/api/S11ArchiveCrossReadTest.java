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

import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.query.ArchiveFormat;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * S11 section 9 (read hardening item 27): the tar-family and zip-family archives made by this library are read with independent
 * tools rather than our own test helpers (Python {@code tarfile} and {@code zipfile}, the system {@code tar}, {@code unzip} and
 * {@code 7z}) and compared member by member (name, type, mode, size, SHA-1, time, link target) with the same kind of archive that
 * real hg makes from the same revision and reads with the same tools.
 */
class S11ArchiveCrossReadTest {
    private static final String NODE = "2fbd8bdd5c44e9c9fe3743840902b79bea3568c1";

    private static final String SCRIPT = """
            import sys, tarfile, zipfile, hashlib, json
            path, kind = sys.argv[1], sys.argv[2]
            out = []
            if kind in ('zip', 'uzip'):
                with zipfile.ZipFile(path) as z:
                    assert z.testzip() is None
                    for i in z.infolist():
                        mode = (i.external_attr >> 16) & 0o177777
                        isdir = i.filename.endswith('/')
                        data = b'' if isdir else z.read(i)
                        link = data.decode('latin-1') if (mode & 0o170000) == 0o120000 else None
                        out.append([i.filename, 'dir' if isdir else ('symlink' if link is not None else 'file'), mode & 0o7777, len(data),
                                    hashlib.sha1(data).hexdigest(), list(i.date_time), link, i.compress_type == 0])
            else:
                with tarfile.open(path, 'r:*') as t:
                    for m in t:
                        data = t.extractfile(m).read() if m.isfile() else b''
                        out.append([m.name, 'dir' if m.isdir() else ('symlink' if m.issym() else 'file'), m.mode & 0o7777, len(data) if m.isfile() else m.size,
                                    hashlib.sha1(data).hexdigest(), int(m.mtime), m.linkname if m.issym() else None, None])
            json.dump(out, sys.stdout)
            """;

    private static String run(Path cwd, String... cmd) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(cwd.toFile()).redirectErrorStream(true);
        pb.environment().put("LC_ALL", "C");
        Process p = pb.start();
        byte[] o = p.getInputStream().readAllBytes();
        assertThat(p.waitFor(120, TimeUnit.SECONDS)).isTrue();
        assertThat(p.exitValue()).as(String.join(" ", cmd) + ": " + new String(o, StandardCharsets.UTF_8)).isZero();
        return new String(o, StandardCharsets.UTF_8);
    }

    private static boolean has(String tool) {
        for (String d : System.getenv("PATH").split(":")) {
            if (Files.isExecutable(Path.of(d, tool))) {
                return true;
            }
        }
        return false;
    }

    @Test
    void tarAndZipFamiliesReadTheSameInIndependentTools() throws Exception {
        Assumptions.assumeTrue(TestHg.available() && has("python3"));
        Path root = Vectors.bundle("S11", "repos.tar.xz").freshCopy("basic");
        Path work = SafeFiles.newTempDir("archx");
        Path scripts = SafeFiles.newTempDir("archx-script");
        try {
            Path py = scripts.resolve("read.py");
            Files.writeString(py, SCRIPT);
            Path repo = root.resolve("basic");
            Files.createDirectories(work.resolve("ours"));
            Files.createDirectories(work.resolve("hg"));
            String[][] kinds = {{"tar", "tar", "x.tar"}, {"tgz", "tgz", "x.tgz"}, {"tbz2", "tbz2", "x.tbz2"}, {"txz", "txz", "x.txz"},
                {"zip", "zip", "x.zip"}, {"uzip", "uzip", "x.uzip.zip"}};
            ArchiveFormat[] formats = {ArchiveFormat.TAR, ArchiveFormat.TGZ, ArchiveFormat.TBZ2, ArchiveFormat.TXZ, ArchiveFormat.ZIP, ArchiveFormat.UZIP};
            try (Hg h = Hg.open(repo).includingSecret()) {
                for (int i = 0; i < kinds.length; i++) {
                    String type = kinds[i][0];
                    String name = kinds[i][2];
                    Path ours = work.resolve("ours").resolve(name);
                    Path theirs = work.resolve("hg").resolve(name);
                    h.archive().setRevision(new RevisionSelector.Any(NODE)).setFormat(formats[i]).setDestination(ours).setPrefix("x").call();
                    TestHg.Out o = TestHg.run(repo, "archive", "-r", NODE, "-t", type, "-p", "x", theirs.toString());
                    assertThat(o.rc()).as("hg archive " + type + ": " + o.out()).isZero();
                    String a = run(scripts, "python3", "-I", py.toString(), ours.toString(), type);
                    String b = run(scripts, "python3", "-I", py.toString(), theirs.toString(), type);
                    assertThat(a).as("독립 도구로 읽은 %s 구성원", type).isEqualTo(b);
                    assertThat(a).contains("x/");
                    // integrity check by the system tools
                    switch (type) {
                        case "tar", "tgz", "tbz2", "txz" -> {
                            List<String> ours1 = new ArrayList<>(List.of(run(scripts, "tar", "-tvf", ours.toString()).split("\n")));
                            List<String> hg1 = new ArrayList<>(List.of(run(scripts, "tar", "-tvf", theirs.toString()).split("\n")));
                            assertThat(stripTimes(ours1)).as("tar -tvf %s", type).isEqualTo(stripTimes(hg1));
                        }
                        default -> {
                            if (has("unzip")) {
                                run(scripts, "unzip", "-tqq", ours.toString());
                            }
                            if (has("7z")) {
                                run(scripts, "7z", "t", "-bd", ours.toString());
                            }
                        }
                    }
                }
            }
        } finally {
            SafeFiles.deleteTree(root);
            SafeFiles.deleteTree(work);
            SafeFiles.deleteTree(scripts);
        }
    }

    /** Reads a revision containing a name longer than 100 bytes, a non-UTF-8 name and a symlink with independent tools and compares it with hg's archive. */
    @Test
    void longNonUtf8AndSymlinkMembersReadTheSameAsHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available() && has("python3"));
        Path work = SafeFiles.newTempDir("archx-names");
        Path scripts = SafeFiles.newTempDir("archx-script");
        try {
            Path py = scripts.resolve("read.py");
            Files.writeString(py, SCRIPT);
            Path repo = work.resolve("r");
            Files.createDirectories(repo);
            run(repo, "bash", "-c", "set -e; export HGRCPATH=/dev/null; ulimit -v 4000000; /usr/bin/hg init .; "
                    + "n=$(printf 'n%.0s' $(seq 1 120)); d=$(printf 'd%.0s' $(seq 1 90)); mkdir -p $d/$d; echo long > $n; echo deep > $d/$d/$n; "
                    + "echo latin > \"$(printf 'caf\\351')\"; echo han > '\ud55c\uae00'; ln -s $d/$d/$n longlink; ln -s \"$(printf 'caf\\351')\" rawlink; "
                    + "echo x > exe; chmod +x exe; /usr/bin/hg commit -A -q -u t -d '1700000000 0' -m names");
            String node = run(repo, "bash", "-c", "HGRCPATH=/dev/null /usr/bin/hg log -r tip -T '{node}'").trim();
            // standard hg 7.2 ends with an exception while building a zip that contains non-UTF-8 names, so the zip is compared on a child revision without those two members
            run(repo, "bash", "-c", "set -e; export HGRCPATH=/dev/null; /usr/bin/hg rm -q \"$(printf 'caf\\351')\" rawlink; /usr/bin/hg commit -q -u t -d '1700000000 0' -m utf8");
            String utf8Node = run(repo, "bash", "-c", "HGRCPATH=/dev/null /usr/bin/hg log -r tip -T '{node}'").trim();
            String[][] kinds = {{"tar", "x.tar"}, {"tgz", "x.tgz"}, {"zip", "x.zip"}};
            ArchiveFormat[] formats = {ArchiveFormat.TAR, ArchiveFormat.TGZ, ArchiveFormat.ZIP};
            try (Hg h = Hg.open(repo)) {
                for (int i = 0; i < kinds.length; i++) {
                    String type = kinds[i][0];
                    String rev = type.equals("zip") ? utf8Node : node;
                    Path ours = work.resolve("ours-" + kinds[i][1]);
                    Path theirs = work.resolve("hg-" + kinds[i][1]);
                    h.archive().setRevision(new RevisionSelector.Any(rev)).setFormat(formats[i]).setDestination(ours).setPrefix("x").call();
                    TestHg.Out o = TestHg.run(repo, "archive", "-r", rev, "-t", type, "-p", "x", theirs.toString());
                    assertThat(o.rc()).as("hg archive " + type + ": " + o.out()).isZero();
                    String a = run(scripts, "python3", "-I", py.toString(), ours.toString(), type);
                    assertThat(a).as(type).isEqualTo(run(scripts, "python3", "-I", py.toString(), theirs.toString(), type));
                    assertThat(a).contains("symlink").contains("n".repeat(120));
                }
            }
        } finally {
            SafeFiles.deleteTree(work);
            SafeFiles.deleteTree(scripts);
        }
    }

    /** Removes the date and time columns from a {@code tar -tvf} line (only the part from the owner column up to the size is compared). */
    private static List<String> stripTimes(List<String> lines) {
        List<String> out = new ArrayList<>();
        for (String l : lines) {
            String[] p = l.split("\\s+", 6);
            out.add(p[0] + " " + p[2] + " " + (p.length > 5 ? p[5].replaceFirst("^\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2} ", "") : ""));
        }
        return out;
    }
}
