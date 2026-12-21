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
package io.github.search5.hg4j.internal.query;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.archive.TarWriter;
import io.github.search5.hg4j.internal.archive.ZipWriter;
import io.github.search5.hg4j.internal.common.FileIdentity;
import io.github.search5.hg4j.internal.common.WindowsNames;
import io.github.search5.hg4j.internal.common.FileMatcher;
import io.github.search5.hg4j.internal.common.FilePatterns;
import io.github.search5.hg4j.internal.common.Filesets;
import io.github.search5.hg4j.internal.common.HgInputException;
import io.github.search5.hg4j.internal.common.RepoPathRules;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Writes archives of a revision: {@code tar}, {@code tgz}, {@code tbz2}, {@code txz}, {@code zip}, {@code uzip} streams and
 * the {@code files} type (plain files in a directory).
 *
 * <p>Members are streamed one at a time and no temporary file is used. All members are validated first (unsafe paths, no matching
 * file, missing objects); if any check fails, nothing is written. {@code [decode]} filters are not applied.
 *
 * @implNote The member list is sorted by unsigned path bytes. For largefiles repositories the {@code .hglf/} standins are
 *     archived under the large file's name. The metadata file {@code .hg_archival.txt} is added only if it also matches the
 *     include and exclude patterns (observed: it is dropped when include patterns exist that do not match it). A real
 *     {@code OutOfMemoryError} becomes a {@code RESOURCE} error. The {@code files} type refuses to write through a symbolic link
 *     inside the destination, refuses names that the file system turns into {@code .hg} and, on failure, deletes everything
 *     the call created.
 */
public final class Archiver {
    private Archiver() {}

    /**
     * Archive request.
     *
     * @param type one of {@code files}, {@code tar}, {@code tgz}, {@code tbz2}, {@code txz}, {@code zip}, {@code uzip}
     * @param prefix directory prefix inside the archive as text; {@code null}, empty or {@code .} for none. Not allowed for
     *     {@code files}
     * @param includes include patterns ({@code -I})
     * @param excludes exclude patterns ({@code -X})
     * @param meta whether to add the {@code .hg_archival.txt} metadata file
     */
    public record Request(String type, @Nullable String prefix, List<String> includes, List<String> excludes, boolean meta) {}

    /** Hook for progress and cancellation, called around each file written. */
    @FunctionalInterface
    public interface Step {
        /**
         * Called with 0 before a file is written and with the file size after it was written.
         *
         * @param bytes size of the file just written, or 0
         * @throws IOException to abort; everything the call created is deleted
         */
        void step(long bytes) throws IOException;
    }

    private record Member(byte[] name, char flag, String nodeHex) {}

    private static final Set<String> TYPES = Set.of("files", "tar", "tgz", "tbz2", "txz", "zip", "uzip");

    /** Validates and determines the member list and the prefix (returned through {@code prefixOut}). */
    private static List<Member> members(Query q, int rev, Request r, byte[][] prefixOut) throws IOException {
        if (!TYPES.contains(r.type())) {
            throw new QueryException(HgErrorKind.USAGE, "unknown archive type");
        }
        if (rev < 0) {
            throw new QueryException(HgErrorKind.USAGE, "no files match the archive pattern");
        }
        byte[] prefix = new byte[0];
        if (r.prefix() != null && !r.prefix().isEmpty() && !r.prefix().equals(".")) {
            if (r.type().equals("files")) {
                throw new QueryException(HgErrorKind.USAGE, "cannot give prefix when archiving to files");
            }
            prefix = r.prefix().getBytes(StandardCharsets.UTF_8);
        }
        if (prefix.length > 0) {
            byte[] p = prefix[prefix.length - 1] == '/' ? Arrays.copyOf(prefix, prefix.length - 1) : prefix;
            if (!RepoPathRules.isValidArchivePath(p)) {
                throw new QueryException(HgErrorKind.PATH, "the archive prefix is not allowed");
            }
            prefix = Arrays.copyOf(p, p.length + 1);
            prefix[p.length] = '/';
        }
        prefixOut[0] = prefix;
        FileMatcher matcher = matcher(q, rev, r);
        boolean largefiles = q.state().repo().requirements().contains("largefiles");
        ManifestText m = q.mf(rev);
        List<Member> out = new ArrayList<>();
        List<RepoPathRules.Entry> shown = new ArrayList<>();
        Set<String> names = new HashSet<>();
        byte[] standin = ".hglf/".getBytes(StandardCharsets.US_ASCII);
        for (int l = 0; l < m.length(); l = m.next(l)) {
            byte[] path = m.path(l);
            if (!test(matcher, path)) {
                continue;
            }
            byte[] name = path;
            if (largefiles && path.length > standin.length && Arrays.equals(path, 0, standin.length, standin, 0, standin.length)) {
                name = Arrays.copyOfRange(path, standin.length, path.length);
            }
            if (!names.add(new String(name, StandardCharsets.ISO_8859_1))) {
                throw new QueryException(HgErrorKind.PATH, "two members have the same name in the archive");
            }
            char flag = m.flag(l);
            out.add(new Member(name, flag, m.nodeHex(l)));
            shown.add(new RepoPathRules.Entry(name, flag == 0 ? "" : String.valueOf(flag)));
        }
        if (out.isEmpty()) {
            throw new QueryException(HgErrorKind.USAGE, "no files match the archive pattern");
        }
        for (RepoPathRules.Entry e : shown) {
            if (!RepoPathRules.isValidArchivePath(e.path())) {
                throw new QueryException(HgErrorKind.PATH, "a member path is not allowed in an archive");
            }
        }
        if (!RepoPathRules.isValidTree(shown)) {
            throw new QueryException(HgErrorKind.PATH, "member paths conflict with each other");
        }
        out.sort((a, b) -> Arrays.compareUnsigned(a.name(), b.name()));
        // If any object is missing, report all affected files and write nothing.
        List<QueryException.MissingObject> missing = new ArrayList<>();
        for (Member mem : out) {
            QueryException.MissingObject mo = q.missingObject(rev, mem.name());
            if (mo != null) {
                missing.add(mo);
            }
        }
        if (!missing.isEmpty()) {
            throw new QueryException("objects are missing from this repository: " + missing.get(0).path(), missing);
        }
        return out;
    }

    /** Include and exclude patterns: {@code set:} is evaluated against the archived revision and pattern files are read only below the repository root. */
    private static FileMatcher matcher(Query q, int rev, Request r) throws IOException {
        Path root = q.state().repo().layout().root();
        try {
            return FilePatterns.includeExclude(root, r.includes(), r.excludes(),
                    expression -> Filesets.matcher(expression, new FilesetRevision(q, rev), root));
        } catch (HgInputException e) {
            throw input(e);
        }
    }

    private static boolean test(FileMatcher matcher, byte[] path) throws IOException {
        try {
            return matcher.matches(path);
        } catch (HgInputException e) {
            throw input(e);
        } catch (java.io.UncheckedIOException e) {
            throw e.getCause();
        }
    }

    /** Maps a bad pattern to a usage error and an exceeded limit to a resource error; a read error while evaluating an expression (such as a missing revision) is passed on unchanged. */
    private static IOException input(HgInputException e) {
        if (e.getCause() instanceof java.io.UncheckedIOException u) {
            return u.getCause();
        }
        return new QueryException(e.kind() == HgInputException.Kind.RESOURCE ? HgErrorKind.RESOURCE : HgErrorKind.USAGE,
                String.valueOf(e.getMessage()));
    }

    /** The metadata file must also match -I/-X to be included (observed: with include patterns it is dropped). */
    private static boolean metaWanted(Query q, int rev, Request r) throws IOException {
        return test(matcher(q, rev, r), ".hg_archival.txt".getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    /**
     * Streams a tar-family or zip archive to {@code out}.
     *
     * @param q query context
     * @param rev revision number
     * @param r request; the type must not be {@code files}
     * @param out destination; flushed but not closed
     * @return number of members written, including the metadata file
     * @throws IOException on read or write failure
     * @throws QueryException {@code USAGE} for an unknown type, a prefix with {@code files} or no matching file, {@code PATH}
     *     for unsafe or conflicting member paths, {@code LFS_MISSING} if objects are missing, {@code RESOURCE} if the heap
     *     is exhausted
     * @implNote The compression trailer is finished here, not by the caller, except when the heap runs out; then the trailer is
     *     not written and the stream stays incomplete.
     */
    public static long write(Query q, int rev, Request r, OutputStream out) throws IOException {
        try {
            return writeStream(q, rev, r, out);
        } catch (OutOfMemoryError e) {
            // On real heap exhaustion end with a resource error instead of OutOfMemoryError; the compression trailer is not written.
            throw new QueryException(HgErrorKind.RESOURCE, "not enough memory to finish the archive");
        }
    }

    private static long writeStream(Query q, int rev, Request r, OutputStream out) throws IOException {
        byte[][] prefixBox = new byte[1][];
        List<Member> members = members(q, rev, r, prefixBox);
        byte[] prefix = prefixBox[0];
        long mtime = q.info(rev).time();
        byte[] meta = r.meta() && metaWanted(q, rev, r) ? ArchiveMeta.text(q, rev) : null;
        OutputStream target = switch (r.type()) {
            case "tgz" -> new java.util.zip.GZIPOutputStream(out, 1 << 16);
            case "tbz2" -> new io.github.search5.hg4j.internal.compress.Bzip2OutputStream(out, 9);
            case "txz" -> new org.tukaani.xz.XZOutputStream(out, new org.tukaani.xz.LZMA2Options());
            default -> out;
        };
        long count = 0;
        if (r.type().equals("zip") || r.type().equals("uzip")) {
            ZipWriter z = new ZipWriter(target, r.type().equals("uzip"));
            if (meta != null) {
                z.entry(concat(prefix, ".hg_archival.txt".getBytes(StandardCharsets.US_ASCII)), meta.length, 0100644, mtime,
                        s -> s.write(meta));
                count++;
            }
            for (Member m : members) {
                HeapInjection.point("archive.member");
                long size = q.size(rev, m.name());
                if (m.flag() == 'l') {
                    z.entry(concat(prefix, m.name()), size, 0120777, mtime, s -> q.cat(rev, m.name(), s));
                } else {
                    z.entry(concat(prefix, m.name()), size, 0100000 | (m.flag() == 'x' ? 0755 : 0644), mtime,
                            s -> q.cat(rev, m.name(), s));
                }
                count++;
            }
            z.finish();
        } else {
            TarWriter t = new TarWriter(target);
            if (meta != null) {
                t.fileHeader(concat(prefix, ".hg_archival.txt".getBytes(StandardCharsets.US_ASCII)), meta.length, 0644, mtime);
                t.content().write(meta);
                t.endContent(meta.length);
                count++;
            }
            for (Member m : members) {
                HeapInjection.point("archive.member");
                if (m.flag() == 'l') {
                    ByteArrayOutputStream link = new ByteArrayOutputStream();
                    q.cat(rev, m.name(), link);
                    t.link(concat(prefix, m.name()), link.toByteArray(), mtime);
                } else {
                    long size = q.size(rev, m.name());
                    t.fileHeader(concat(prefix, m.name()), size, m.flag() == 'x' ? 0755 : 0644, mtime);
                    long n = q.cat(rev, m.name(), t.content());
                    if (n != size) {
                        throw new IOException("a member's content length differs from its recorded length");
                    }
                    t.endContent(size);
                }
                count++;
            }
            t.finish();
        }
        if (target != out) {
            if (target instanceof org.tukaani.xz.XZOutputStream x) {
                x.finish();
            } else if (target instanceof java.util.zip.GZIPOutputStream g) {
                g.finish();
            } else if (target instanceof io.github.search5.hg4j.internal.compress.Bzip2OutputStream b) {
                b.finish();
            }
        }
        out.flush();
        return count;
    }

    /**
     * Writes the {@code files} type: the members become files in a directory.
     *
     * <p>On failure, what this call created is deleted. Symbolic links inside the destination are never followed.
     *
     * @param q query context
     * @param rev revision number
     * @param r request
     * @param dest destination directory; created if missing
     * @return number of members written, including the metadata file
     * @throws IOException on failure; {@code PATH} errors for unsafe destinations
     */
    public static long writeFiles(Query q, int rev, Request r, Path dest) throws IOException {
        return writeFiles(q, rev, r, dest, bytes -> { });
    }

    /**
     * Like {@link #writeFiles(Query, int, Request, Path)} but reports progress to {@code step}; if {@code step} throws, what
     * this call created is deleted and the exception is rethrown.
     */
    public static long writeFiles(Query q, int rev, Request r, Path dest, Step step) throws IOException {
        byte[][] prefixBox = new byte[1][];
        List<Member> members = members(q, rev, r, prefixBox);
        byte[] prefix = prefixBox[0];
        long mtime = q.info(rev).time();
        List<Path> created = new ArrayList<>();
        boolean destExisted = Files.exists(dest, LinkOption.NOFOLLOW_LINKS);
        try {
            if (!destExisted) {
                Files.createDirectories(dest);
                created.add(dest);
            } else if (Files.isSymbolicLink(dest) || !Files.isDirectory(dest)) {
                throw new QueryException(HgErrorKind.PATH, "the destination is not a folder");
            }
            long count = 0;
            if (r.meta() && metaWanted(q, rev, r)) {
                byte[] meta = ArchiveMeta.text(q, rev);
                Path p = target(dest, concat(prefix, ".hg_archival.txt".getBytes(StandardCharsets.US_ASCII)), created);
                Files.write(p, meta);
                created.add(p);
                finish(p, 0644, mtime);
                count++;
            }
            for (Member m : members) {
                HeapInjection.point("archive.member");
                step.step(0);
                Path p = target(dest, concat(prefix, m.name()), created);
                if (m.flag() == 'l') {
                    ByteArrayOutputStream link = new ByteArrayOutputStream();
                    q.cat(rev, m.name(), link);
                    for (byte c : link.toByteArray()) {
                        if (c == 0) {
                            throw new QueryException(HgErrorKind.PATH, "a symbolic link target contains a NUL byte");
                        }
                    }
                    try {
                        Files.createSymbolicLink(p, p.getFileSystem().getPath(link.toString(StandardCharsets.UTF_8)));
                    } catch (UnsupportedOperationException | java.nio.file.FileSystemException e) {
                        // File system without symbolic links: write a plain file holding the target text, as Mercurial does.
                        Files.write(p, link.toByteArray(), java.nio.file.StandardOpenOption.CREATE_NEW);
                    }
                    created.add(p);
                } else {
                    created.add(p);
                    try (OutputStream o = Files.newOutputStream(p, java.nio.file.StandardOpenOption.CREATE_NEW,
                            java.nio.file.StandardOpenOption.WRITE)) {
                        q.cat(rev, m.name(), o);
                    }
                    finish(p, m.flag() == 'x' ? 0755 : 0644, mtime);
                    step.step(Files.size(p));
                }
                count++;
            }
            return count;
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            for (int i = created.size() - 1; i >= 0; i--) {
                try {
                    Files.deleteIfExists(created.get(i));
                } catch (IOException ignore) {
                    // what cannot be deleted stays
                }
            }
            if (e instanceof OutOfMemoryError) {
                throw new QueryException(HgErrorKind.RESOURCE, "not enough memory to finish the archive");
            }
            throw e;
        }
    }

    private static void finish(Path p, int mode, long mtime) throws IOException {
        try {
            Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(mode == 0755 ? "rwxr-xr-x" : "rw-r--r--"));
        } catch (UnsupportedOperationException e) {
            // file system without POSIX permissions (Windows)
        }
        Files.setLastModifiedTime(p, FileTime.fromMillis(mtime * 1000));
    }

    /** Path inside the destination: refuses a symbolic link on the way and creates missing directories. */
    private static Path target(Path dest, byte[] name, List<Path> created) throws IOException {
        String rel = new String(name, StandardCharsets.UTF_8);
        Path cur = dest;
        String[] parts = rel.split("/");
        if (WindowsNames.appliesTo(dest) && !Arrays.stream(parts).allMatch(WindowsNames::safe)) {
            throw new QueryException(HgErrorKind.PATH, "a member name cannot be created on this file system");
        }
        for (int i = 0; i < parts.length - 1; i++) {
            cur = cur.resolve(parts[i]);
            if (Files.isSymbolicLink(cur)) {
                throw new QueryException(HgErrorKind.PATH, "a member would be written through a symbolic link");
            }
            if (!Files.exists(cur, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectory(cur);
                created.add(cur);
            }
            refuseDotHg(cur.getParent(), parts[i]);
        }
        Path file = cur.resolve(parts[parts.length - 1]);
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new QueryException(HgErrorKind.PATH, "a member already exists in the destination");
        }
        // Whether the last name becomes ".hg" is only known by creating it: create, check, delete.
        Files.createFile(file);
        try {
            refuseDotHg(cur, parts[parts.length - 1]);
        } finally {
            Files.delete(file);
        }
        return file;
    }

    /** Refuses the name if the file system maps it to {@code .hg}. */
    private static void refuseDotHg(Path dir, String name) throws IOException {
        if (FileIdentity.isDotHg(dir, name)) {
            throw new QueryException(HgErrorKind.PATH, "a member path is a repository folder on this file system");
        }
    }
}
