# Image for the environment tests (ENV): a real OpenSSH sshd, JRE 21, hg 7.2.6 (standard build) and hg 7.2.6 with the Rust extensions (installed via pip as described in `hg help rust`).
FROM eclipse-temurin:21-jre
RUN apt-get update && apt-get install -y --no-install-recommends openssh-server openssh-client python3-venv python3-dev gcc libc6-dev cargo \
 && rm -rf /var/lib/apt/lists/*
RUN python3 -m venv /opt/hg72 && /opt/hg72/bin/pip install --no-cache-dir mercurial==7.2.6
RUN python3 -m venv /opt/hgrust && /opt/hgrust/bin/pip install --no-cache-dir mercurial==7.2.6 --config-settings=--global-option=--rust --no-binary mercurial
RUN useradd -m -s /bin/sh hg && echo 'hg:pw1234' | chpasswd && useradd -m -s /bin/sh other \
 && mkdir -p /home/hg/.ssh /srv /run/sshd && chown -R hg:hg /srv /home/hg/.ssh && chmod 700 /home/hg/.ssh \
 && ssh-keygen -A && ln -s /opt/hg72/bin/hg /usr/local/bin/hg \
 && printf 'PasswordAuthentication no\nPubkeyAuthentication yes\nKbdInteractiveAuthentication no\nPermitRootLogin no\nLogLevel VERBOSE\n' > /etc/ssh/sshd_config.d/hg4j.conf
EXPOSE 22
CMD ["/usr/sbin/sshd", "-D", "-e"]
