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

import io.github.search5.hg4j.server.HgSshServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Semaphore;
import org.apache.sshd.server.Environment;
import org.apache.sshd.server.ExitCallback;
import org.apache.sshd.server.channel.ChannelSession;
import org.apache.sshd.server.command.Command;
import org.apache.sshd.server.command.CommandFactory;

/**
 * Example wiring kept in the test sources, showing how yona hosts {@link HgSshServer} on MINA SSHD. A {@code
 * CommandFactory} parses the exec command text {@code hg -R <path> serve --stdio} (written with {@code <path>} as a
 * placeholder), locates the repository, and hands the channel's input, output and error streams to {@link
 * HgSshServer#handle}; if no repository is found it reports the reason with {@link HgSshServer#reject}.
 * Authentication (public key) belongs to {@code SshServer}; this adapter passes the authenticated user name to {@link
 * Lookup}. Any other command (a shell or another program) is not run: a message is written to the error channel and the
 * exit code is 255.
 * When a connection ends the exit code is 0 for normal completion and 255 for a rejection or an I/O error on the
 * streams (a failure judged by the server makes {@code handle} write to the error channel and return normally, so that
 * is 0).
 */
public final class MinaSshdAdapter implements CommandFactory {
    /**
     * Finds the server object from the user and the repository path (the {@code -R} value of the command). {@code null}
     * rejects the connection.
     */
    public interface Lookup {
        Target find(String user, String repoPath);
    }

    /** The server object of the repository that was found, and whether this user is read-only. */
    public record Target(HgSshServer server, boolean readOnly) {}

    private final Lookup lookup;
    /** Exit codes of finished connections (checked by the tests). */
    public final List<Integer> exitCodes = Collections.synchronizedList(new ArrayList<>());
    /** The command texts received. */
    public final List<String> commands = Collections.synchronizedList(new ArrayList<>());
    /** One permit is released each time a connection finishes. */
    public final Semaphore finished = new Semaphore(0);
    /** Exceptions of connections that ended with an I/O error on the streams. */
    public final List<Throwable> ioFailures = Collections.synchronizedList(new ArrayList<>());
    /** Exceptions thrown while handling a connection. */
    public final List<Throwable> failures = Collections.synchronizedList(new ArrayList<>());

    public MinaSshdAdapter(Lookup lookup) {
        this.lookup = lookup;
    }

    @Override
    public Command createCommand(ChannelSession channel, String command) {
        commands.add(command);
        return new HgCommand(command, channel.getSession().getUsername());
    }

    /**
     * Extracts the path from {@code hg -R <path> serve --stdio} (a path wrapped in single quotes is also accepted);
     * returns {@code null} when the command has a different shape.
     */
    static String repoPath(String command) {
        String[] w = command.trim().split(" +");
        if (w.length != 5 || !w[0].equals("hg") || !w[1].equals("-R") || !w[3].equals("serve") || !w[4].equals("--stdio")) {
            return null;
        }
        String p = w[2];
        if (p.length() >= 2 && p.startsWith("'") && p.endsWith("'")) {
            p = p.substring(1, p.length() - 1);
        }
        return p.isEmpty() ? null : p;
    }

    private final class HgCommand implements Command {
        private final String command;
        private final String user;
        private InputStream in;
        private OutputStream out;
        private OutputStream err;
        private ExitCallback exit;
        private Thread thread;

        HgCommand(String command, String user) {
            this.command = command;
            this.user = user;
        }

        @Override
        public void setInputStream(InputStream in) {
            this.in = in;
        }

        @Override
        public void setOutputStream(OutputStream out) {
            this.out = out;
        }

        @Override
        public void setErrorStream(OutputStream err) {
            this.err = err;
        }

        @Override
        public void setExitCallback(ExitCallback callback) {
            this.exit = callback;
        }

        @Override
        public void start(ChannelSession channel, Environment env) {
            thread = new Thread(this::run, "hg-ssh-" + user);
            thread.setDaemon(true);
            thread.start();
        }

        private void run() {
            int rc = 0;
            try {
                String path = repoPath(command);
                if (path == null) {
                    err.write(("unsupported command\n").getBytes(StandardCharsets.UTF_8));
                    err.flush();
                    rc = 255;
                } else {
                    Target t = lookup.find(user, path);
                    if (t == null) {
                        HgSshServer.reject(in, out, err, "access denied");
                        rc = 255;
                    } else {
                        t.server().handle(in, out, err, t.readOnly());
                    }
                }
            } catch (IOException e) {
                ioFailures.add(e);
                rc = 255;
            } catch (RuntimeException | Error e) {
                failures.add(e);
                rc = 255;
            }
            exitCodes.add(rc);
            finished.release();
            exit.onExit(rc);
        }

        @Override
        public void destroy(ChannelSession channel) {
            if (thread != null) {
                thread.interrupt();
            }
        }
    }
}
