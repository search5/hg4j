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
 * 시험 소스에 둔 연결 예시(yona 가 MINA SSHD 위에 {@link HgSshServer} 를 올리는 방식): {@code CommandFactory} 가 실행 요청(exec)의
 * 명령 글 {@code hg -R <경로> serve --stdio} 를 풀어 저장소를 찾고, 찾으면 {@link HgSshServer#handle} 에 채널의 입력, 출력, 오류
 * 흐름을 넘기고, 못 찾으면 {@link HgSshServer#reject} 로 이유를 보인다. 인증(공개키)은 {@code SshServer} 의 몫이고 이 어댑터는
 * 인증된 사용자 이름을 {@link Lookup} 에 넘긴다. 다른 명령(셸, 다른 프로그램)은 실행하지 않고 오류 채널에 글을 쓰고 255 로 끝낸다.
 * 접속이 끝나면 종료 코드는 정상 0, 거절과 흐름의 입출력 오류 255 이다(서버가 판단한 실패는 {@code handle} 이 오류 채널에 글을 쓰고 정상으로
 * 돌아오므로 0 이다).
 */
public final class MinaSshdAdapter implements CommandFactory {
    /** 사용자와 저장소 경로(명령의 {@code -R} 값)로 서버 객체를 찾는다. {@code null} 이면 접속 거절. */
    public interface Lookup {
        Target find(String user, String repoPath);
    }

    /** 찾은 저장소의 서버 객체와 이 사용자의 읽기 전용 여부. */
    public record Target(HgSshServer server, boolean readOnly) {}

    private final Lookup lookup;
    /** 끝난 접속의 종료 코드(시험이 확인한다). */
    public final List<Integer> exitCodes = Collections.synchronizedList(new ArrayList<>());
    /** 받은 명령 글. */
    public final List<String> commands = Collections.synchronizedList(new ArrayList<>());
    /** 접속이 끝날 때마다 허가가 하나 늘어난다. */
    public final Semaphore finished = new Semaphore(0);
    /** 흐름의 입출력 오류로 끝난 접속의 예외. */
    public final List<Throwable> ioFailures = Collections.synchronizedList(new ArrayList<>());
    /** 처리 중 던져진 예외. */
    public final List<Throwable> failures = Collections.synchronizedList(new ArrayList<>());

    public MinaSshdAdapter(Lookup lookup) {
        this.lookup = lookup;
    }

    @Override
    public Command createCommand(ChannelSession channel, String command) {
        commands.add(command);
        return new HgCommand(command, channel.getSession().getUsername());
    }

    /** {@code hg -R <경로> serve --stdio} 에서 경로를 뽑는다(작은따옴표로 싼 것도 허용). 모양이 다르면 {@code null}. */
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
