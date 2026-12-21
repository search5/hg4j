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
 * 시험용 임시 폴더. 모든 임시 폴더는 한 뿌리 아래에만 만들고, 지우기는 그 뿌리 안의 전체 경로만 받는다
 * (상대 경로, 뿌리 밖, 뿌리 자신, ".." 가 든 경로는 거절). 지울 때 심볼릭 링크는 따라가지 않고 링크만 지운다.
 * 뿌리는 JVM 이 끝날 때 지운다.
 */
public final class SafeFiles {
    private static final Object LOCK = new Object();
    private static Path root;

    private SafeFiles() {}

    /** 임시 폴더 뿌리(처음 부를 때 {@code java.io.tmpdir} 아래에 만든다). */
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
                        // 종료 중에는 더 할 수 있는 일이 없다
                    }
                }));
            }
            return root;
        }
    }

    /** 뿌리 아래의 새 빈 폴더. */
    public static Path newTempDir(String prefix) throws IOException {
        return Files.createTempDirectory(root(), prefix);
    }

    /** 뿌리 안의 폴더(또는 파일)를 통째로 지운다. 없으면 아무 일도 하지 않는다. */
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
                Files.delete(file); // 링크는 링크 자체만 지워진다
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
