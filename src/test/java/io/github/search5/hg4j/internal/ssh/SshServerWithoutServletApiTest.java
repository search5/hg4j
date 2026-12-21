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
package io.github.search5.hg4j.internal.ssh;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * An application that uses only the SSH server does not put the servlet API on its classpath (the servlet API is a
 * compileOnly dependency of the product). Building an {@code HgSshServer} and serving a session in a class loader that
 * has no servlet classes must not raise {@code NoClassDefFoundError} (found by the measurement program in V15).
 */
class SshServerWithoutServletApiTest {
    @Test
    void sshServerBuildsAndServesWithoutServletClasses() throws Exception {
        Path tmp = SafeFiles.newTempDir("ssh-noservlet-");
        try {
            Path repo = tmp.resolve("r");
            Files.createDirectories(repo.resolve(".hg/store"));
            Files.writeString(repo.resolve(".hg/requires"), "revlogv1\nstore\nfncache\ndotencode\n", StandardCharsets.UTF_8);
            List<URL> urls = new ArrayList<>();
            for (String e : System.getProperty("java.class.path").split(File.pathSeparator)) {
                String lower = e.toLowerCase(java.util.Locale.ROOT);
                if (!lower.contains("servlet") && !lower.contains("tomcat") && !lower.contains("jetty")) {
                    urls.add(Path.of(e).toUri().toURL());
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (URLClassLoader cl = new URLClassLoader(urls.toArray(new URL[0]), ClassLoader.getPlatformClassLoader())) {
                assertThat(cl.getResource("jakarta/servlet/http/HttpServlet.class")).isNull();
                Class<?> c = cl.loadClass("io.github.search5.hg4j.internal.ssh.S09SshServeBench");
                c.getMethod("serve", String.class, java.io.InputStream.class, java.io.OutputStream.class).invoke(null, repo.toString(),
                        new ByteArrayInputStream("hello\n".getBytes(StandardCharsets.ISO_8859_1)), out);
            }
            assertThat(out.toString(StandardCharsets.ISO_8859_1)).contains("capabilities:");
        } finally {
            SafeFiles.deleteTree(tmp);
        }
    }

    /** Not only hello: getbundle (HG10) and unbundle also run to the end without servlet classes. */
    @Test
    void getbundleAndUnbundleWorkWithoutServletClasses() throws Exception {
        Path tmp = SafeFiles.newTempDir("ssh-noservlet2-");
        try {
            Path src = tmp.resolve("src");
            Files.move(vectors.Vectors.bundle("S05", "repos.tar.xz").freshCopy("W1-linear").resolve("W1-linear"), src);
            Path dst = tmp.resolve("dst");
            Files.createDirectories(dst.resolve(".hg/store"));
            Files.writeString(dst.resolve(".hg/requires"), "revlogv1\nstore\nfncache\ndotencode\ngeneraldelta\n", StandardCharsets.UTF_8);
            List<URL> urls = new ArrayList<>();
            for (String e : System.getProperty("java.class.path").split(File.pathSeparator)) {
                String lower = e.toLowerCase(java.util.Locale.ROOT);
                if (!lower.contains("servlet") && !lower.contains("tomcat") && !lower.contains("jetty")) {
                    urls.add(Path.of(e).toUri().toURL());
                }
            }
            ByteArrayOutputStream bundle = new ByteArrayOutputStream();
            ByteArrayOutputStream reply = new ByteArrayOutputStream();
            try (URLClassLoader cl = new URLClassLoader(urls.toArray(new URL[0]), ClassLoader.getPlatformClassLoader())) {
                assertThat(cl.getResource("jakarta/servlet/http/HttpServlet.class")).isNull();
                java.lang.reflect.Method serve = cl.loadClass("io.github.search5.hg4j.internal.ssh.S09SshServeBench")
                        .getMethod("serve", String.class, java.io.InputStream.class, java.io.OutputStream.class);
                String get = "getbundle\n* 0\n";
                serve.invoke(null, src.toString(), new ByteArrayInputStream(get.getBytes(StandardCharsets.ISO_8859_1)), bundle);
                assertThat(bundle.size()).isPositive();
                ByteArrayOutputStream push = new ByteArrayOutputStream();
                push.writeBytes("unbundle\nheads 10\n666f726365".getBytes(StandardCharsets.ISO_8859_1));
                push.writeBytes((bundle.size() + 6 + "\n").getBytes(StandardCharsets.ISO_8859_1));
                push.writeBytes("HG10UN".getBytes(StandardCharsets.ISO_8859_1));
                push.writeBytes(bundle.toByteArray());
                push.writeBytes("0\n".getBytes(StandardCharsets.ISO_8859_1));
                serve.invoke(null, dst.toString(), new ByteArrayInputStream(push.toByteArray()), reply);
            }
            try (io.github.search5.hg4j.api.Hg a = io.github.search5.hg4j.api.Hg.open(src);
                    io.github.search5.hg4j.api.Hg b = io.github.search5.hg4j.api.Hg.open(dst)) {
                assertThat(heads(b)).as("받은 head; 서버 답: %s", reply.toString(StandardCharsets.ISO_8859_1)).isEqualTo(heads(a));
            }
        } finally {
            SafeFiles.deleteTree(tmp);
        }
    }

    private static String heads(io.github.search5.hg4j.api.Hg hg) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        io.github.search5.hg4j.server.HgSshServer.builder(hg, io.github.search5.hg4j.server.HgServerPolicy.defaults()).build()
                .handle(new ByteArrayInputStream("heads\n".getBytes(StandardCharsets.ISO_8859_1)), out, null, true);
        return out.toString(StandardCharsets.ISO_8859_1);
    }
}
