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
package vectors;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.util.HashSet;
import java.util.Set;

/**
 * Temporary folders for tests. Every temporary folder is created under a single root, and deletion accepts only absolute paths
 * inside that root: relative paths, paths outside the root, the root itself, and paths containing {@code ..} or {@code .} are
 * rejected. Deletion never follows symbolic links; it removes only the link. The root is deleted when the JVM exits.
 */
public final class SafeFiles {
    private static final Object LOCK = new Object();
    private static Path root;

    private SafeFiles() {}

    /** Returns the root of all temporary folders, created under {@code java.io.tmpdir} on the first call. */
    public static Path root() {
        synchronized (LOCK) {
            if (root == null) {
                try {
                    Path base = Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize();
                    Files.createDirectories(base);
                    root = Files.createTempDirectory(base, "hg4j-vectors-").toRealPath();
                } catch (IOException e) {
                    throw new IllegalStateException("임시 뿌리를 만들 수 없음", e);
                }
                final Path r = root;
                Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                    try {
                        deleteTree(r, true);
                    } catch (IOException | RuntimeException ignored) {
                        // nothing more can be done while the JVM is shutting down
                    }
                }));
            }
            return root;
        }
    }

    /** Creates a new empty folder under the root, with the given name prefix. */
    public static Path newTempDir(String prefix) throws IOException {
        return Files.createTempDirectory(root(), prefix);
    }

    /** Deletes a folder (or file) inside the root together with its contents; does nothing if it does not exist. */
    public static void deleteTree(Path path) throws IOException {
        deleteTree(path, false);
    }

    private static void deleteTree(Path path, boolean allowRoot) throws IOException {
        if (!path.isAbsolute()) {
            throw new IllegalArgumentException("전체 경로가 아님: " + path);
        }
        for (Path part : path) {
            if (part.toString().equals("..") || part.toString().equals(".")) {
                throw new IllegalArgumentException("'.', '..' 이 든 경로: " + path);
            }
        }
        Path r = root();
        if (!path.startsWith(r)) {
            throw new IllegalArgumentException("임시 뿌리 밖의 경로: " + path);
        }
        if (path.equals(r) && !allowRoot) {
            throw new IllegalArgumentException("임시 뿌리 자신은 지우지 않음: " + path);
        }
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Files.walkFileTree(path, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                makeOwnerWritable(dir, true);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file); // for a symbolic link only the link itself is removed
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                if (exc != null) {
                    throw exc;
                }
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /** Adds owner read and write permission (and execute for directories) so that read-only trees can be deleted or overwritten. */
    static void makeOwnerWritable(Path p, boolean dir) throws IOException {
        Set<PosixFilePermission> perms = new HashSet<>(Files.getPosixFilePermissions(p, LinkOption.NOFOLLOW_LINKS));
        perms.add(PosixFilePermission.OWNER_READ);
        perms.add(PosixFilePermission.OWNER_WRITE);
        if (dir) {
            perms.add(PosixFilePermission.OWNER_EXECUTE);
        }
        Files.setPosixFilePermissions(p, perms);
    }
}
