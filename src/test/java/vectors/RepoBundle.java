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
 * 정답의 저장소 묶음({@code repos.tar.xz} 따위). 묶음은 JVM 마다 한 번만 풀어 원본으로 두고(시험은 원본에 쓰지 않는다),
 * 시험은 {@link #freshCopy} 로 매번 새 임시 폴더에 쓸 수 있는 복사본을 받는다.
 *
 * <p>복사본은 심볼릭 링크를 링크로 둔다. 같은 호출에서 함께 복사한 저장소끼리의 하드 링크(예: 연속 로컬 clone)는
 * 복사본에서도 하드 링크로 이어 둔다. 다른 호출의 복사본끼리는 서로 영향이 없다.
 */
public final class RepoBundle {
    private static final Map<Path, RepoBundle> CACHE = new ConcurrentHashMap<>();

    private final Path master;

    private RepoBundle(Path master) {
        this.master = master;
    }

    /** 정답 묶음 파일을 풀어 둔 원본을 돌려준다(처음 한 번만 푼다). */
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

    /** 원본 폴더(읽기 전용으로 쓸 것). */
    public Path master() {
        return master;
    }

    /** 묶음 맨 위의 폴더 이름들(저장소 이름), 정렬됨. */
    public List<String> names() throws IOException {
        List<String> out = new ArrayList<>();
        try (var s = Files.list(master)) {
            s.forEach(p -> out.add(p.getFileName().toString()));
        }
        out.sort(null);
        return out;
    }

    /**
     * 새 임시 폴더를 만들고 거기에 저장소 복사본을 만든다. 돌려주는 값은 그 임시 폴더이고 저장소는 {@code 폴더/이름} 이다.
     * 다 쓴 뒤 {@link SafeFiles#deleteTree} 로 지운다.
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
