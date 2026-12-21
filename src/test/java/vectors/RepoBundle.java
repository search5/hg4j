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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A bundle of reference repositories (for example {@code repos.tar.xz}). Each bundle is extracted once per JVM into a master
 * directory that tests never write to; a test calls {@link #freshCopy} to get a writable copy in a new temporary folder.
 *
 * <p>Symbolic links are copied as links. Hard links between repositories copied in the same call (for example consecutive local
 * clones) are kept as hard links in the copy. Copies made by different calls are independent of each other.
 */
public final class RepoBundle {
    private static final Map<Path, RepoBundle> CACHE = new ConcurrentHashMap<>();

    private final Path master;

    private RepoBundle(Path master) {
        this.master = master;
    }

    /** Returns the extracted master of the given bundle archive; the archive is extracted only on the first call. */
    public static RepoBundle of(Path archive) throws IOException {
        Path key = archive.toAbsolutePath().normalize();
        synchronized (CACHE) {
            RepoBundle b = CACHE.get(key);
            if (b == null) {
                Path dir = SafeFiles.newTempDir("master-");
                TarXz.extract(key, dir);
                b = new RepoBundle(dir);
                CACHE.put(key, b);
            }
            return b;
        }
    }

    /** Returns the master folder, which must be treated as read-only. */
    public Path master() {
        return master;
    }

    /** Returns the sorted names of the top-level folders of the bundle, which are the repository names. */
    public List<String> names() throws IOException {
        List<String> out = new ArrayList<>();
        try (var s = Files.list(master)) {
            s.forEach(p -> out.add(p.getFileName().toString()));
        }
        out.sort(null);
        return out;
    }

    /**
     * Creates a new temporary folder and copies the named repositories into it. The returned value is that folder, and each
     * repository is at {@code folder/name}. Delete the folder with {@link SafeFiles#deleteTree} when done.
     */
    public Path freshCopy(String... repoNames) throws IOException {
        Path dest = SafeFiles.newTempDir("copy-");
        Map<Object, Path> linked = new HashMap<>();
        for (String name : repoNames) {
            if (name.isEmpty() || name.contains("/") || name.equals("..") || name.equals(".")) {
                throw new IllegalArgumentException("저장소 이름이 아님: " + name);
            }
            Path src = master.resolve(name);
            if (!Files.isDirectory(src, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalArgumentException("묶음에 없는 저장소: " + name);
            }
            copyTree(src, dest.resolve(name), linked);
        }
        return dest;
    }

    private static void copyTree(Path src, Path dst, Map<Object, Path> linked) throws IOException {
        Files.walkFileTree(src, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                Files.createDirectories(dst.resolve(src.relativize(dir).toString()));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Path to = dst.resolve(src.relativize(file).toString());
                if (attrs.isSymbolicLink()) {
                    Files.createSymbolicLink(to, Files.readSymbolicLink(file));
                } else if (attrs.isRegularFile()) {
                    int nlink = (Integer) Files.getAttribute(file, "unix:nlink", LinkOption.NOFOLLOW_LINKS);
                    Object key = attrs.fileKey();
                    Path first = nlink > 1 && key != null ? linked.get(key) : null;
                    if (first != null) {
                        Files.createLink(to, first);
                    } else {
                        Files.copy(file, to);
                        SafeFiles.makeOwnerWritable(to, false);
                        if (nlink > 1 && key != null) {
                            linked.put(key, to);
                        }
                    }
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
