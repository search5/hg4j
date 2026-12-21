FROM alpine:3.20
RUN apk add --no-cache openssh mercurial python3 shadow \
 && adduser -D -s /bin/sh hg && echo 'hg:pw1234' | chpasswd \
 && mkdir -p /home/hg/.ssh /srv && chown -R hg:hg /srv /home/hg/.ssh && chmod 700 /home/hg/.ssh \
 && ssh-keygen -A \
 && printf 'PasswordAuthentication yes\nPubkeyAuthentication yes\nKbdInteractiveAuthentication no\nPermitRootLogin no\nLogLevel VERBOSE\n' >> /etc/ssh/sshd_config
EXPOSE 22
CMD ["/usr/sbin/sshd", "-D", "-e"]
