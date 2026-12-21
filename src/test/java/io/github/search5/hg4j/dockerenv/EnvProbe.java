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
package io.github.search5.hg4j.dockerenv;

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import org.apache.catalina.Context;
import org.apache.catalina.connector.Connector;
import org.apache.catalina.startup.Tomcat;

/** Small executable that runs this library inside a container (test only). Writes its result to standard output, one line at a time. */
public final class EnvProbe {
    private EnvProbe() {}

    public static void main(String[] args) throws Exception {
        switch (args[0]) {
            case "serve" -> serve(Path.of(args[1]), Integer.parseInt(args[2]));
            case "stdio" -> stdio(Path.of(args[1]));
            case "config" -> config(Path.of(args[1]), java.util.Arrays.copyOfRange(args, 2, args.length));
            case "pull" -> pull(Path.of(args[1]), args[2]);
            default -> throw new IllegalArgumentException(args[0]);
        }
    }

    private static void stdio(Path repo) throws Exception {
        try (Hg hg = Hg.open(repo)) {
            io.github.search5.hg4j.server.HgSshServer.builder(hg, HgServerPolicy.defaults()).build().handle(System.in, System.out, System.err, false);
        }
    }

    private static void config(Path repo, String[] keys) throws Exception {
        try (Hg hg = Hg.open(repo)) {
            for (String k : keys) {
                int dot = k.indexOf('.');
                String v = hg.config().get(k.substring(0, dot), k.substring(dot + 1));
                System.out.println(k + "=" + (v == null ? "<unset>" : v));
            }
        }
    }

    private static void pull(Path local, String url) throws Exception {
        var policy = io.github.search5.hg4j.transport.AddressPolicy.builder().allow(java.net.URI.create(url).getHost()).build();
        var env = io.github.search5.hg4j.HgEnvironment.builder().addressPolicy(policy).build();
        try (Hg hg = Hg.open(local, io.github.search5.hg4j.OpenOptions.defaults().environment(env))) {
            var r = hg.pull().setSource(url).setTimeout(java.time.Duration.ofSeconds(60)).call();
            System.out.println("pull: OK " + r.newNodes().size());
        } catch (io.github.search5.hg4j.errors.HgException e) {
            System.out.println("pull: " + e.kind() + " " + e.getMessage());
        }
    }

    private static void serve(Path repo, int port) throws Exception {
        Hg hg = Hg.open(repo);
        HgHttpServer servlet = HgHttpServer.builder(hg, HgServerPolicy.defaults()).allowAnonymousPush(true).enforceWebPermissions(false).build();
        Path base = Files.createTempDirectory("tomcat");
        Tomcat tomcat = new Tomcat();
        tomcat.setBaseDir(base.toString());
        Connector c = new Connector("HTTP/1.1");
        c.setPort(port);
        c.setProperty("address", "0.0.0.0");
        tomcat.getService().addConnector(c);
        tomcat.setConnector(c);
        Context ctx = tomcat.addContext("", base.toString());
        Tomcat.addServlet(ctx, "hg", servlet).addMapping("/*");
        tomcat.start();
        System.out.println("READY");
        tomcat.getServer().await();
    }
}
