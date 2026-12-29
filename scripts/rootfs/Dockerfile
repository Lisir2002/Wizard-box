# 进阶 Linux 环境 rootfs（Alpine 3.25.1 / arm64）。
#
# 默认在下载后由应用解压到私有目录运行；基础镜像锁定为 Alpine 3.25.1 的多架构摘要，
# 构建时指定 --platform linux/arm64；软件包全部按 packages.txt 里的精确版本安装并通过
# arm64 仿真直接执行版本、扩展与关键命令检查，避免出现架构不对、缺包或扩展缺失。
# rootfs 作为 QEMU 虚拟机系统盘来源：
# 包含 OpenRC、e2fsprogs、wmb-agent 与 guest 初始化脚本，安装一次两个引擎即可自动启用。
ARG BASE_IMAGE=alpine:3.25.1@sha256:deacde40308b959536d03736c06b3d40e090189155a25fe244ec5c606cf9dc2e
FROM ${BASE_IMAGE}

ARG ROOTFS_VERSION=dev

COPY packages.txt /tmp/wizard-packages.txt
COPY vm-guest/ /

RUN set -eux; \
    apk add --no-cache \
      $(sed 's/#.*//' /tmp/wizard-packages.txt | xargs); \
    rm -f /tmp/wizard-packages.txt; \
    test -x /usr/libexec/postgresql/postgres; \
    test -x /usr/libexec/postgresql/initdb; \
    test -x /usr/libexec/postgresql/pg_ctl; \
    test -x /usr/libexec/postgresql/psql; \
    test -f /usr/share/postgresql19/extension/vector.control; \
    test -f /usr/lib/postgresql19/vector.so; \
    test -x /usr/bin/curl; \
    test -x /usr/bin/python3; \
    test -x /usr/bin/pip3; \
    test -x /usr/bin/php; \
    test -x /usr/bin/php85; \
    test -x /usr/bin/php83; \
    test -x /usr/sbin/php-fpm85; \
    test -x /usr/sbin/php-fpm83; \
    ln -sfn php-fpm85 /usr/sbin/php-fpm; \
    test -x /usr/bin/composer; \
    test -x /usr/bin/mariadbd; \
    test -x /usr/bin/mariadb; \
    test -x /usr/bin/mariadb-admin; \
    test -x /usr/bin/mariadb-install-db; \
    test -x /usr/sbin/nginx; \
    test -x /usr/bin/node; \
    test -x /usr/bin/npm; \
    test -x /bin/bash; \
    test -x /bin/ls; \
    test -x /bin/ps; \
    test -x /usr/bin/git; \
    test -x /usr/bin/adb; \
    test -x /usr/bin/jq; \
    test -x /usr/bin/zip; \
    test -x /usr/bin/unzip; \
    test -x /usr/bin/vim; \
    test -x /usr/bin/htop; \
    test -x /usr/bin/ncdu; \
    test -x /usr/bin/nmap; \
    test -x /usr/bin/tcpdump; \
    test -x /usr/bin/rg; \
    test -x /usr/bin/fd; \
    test -x /usr/bin/yq; \
    test -x /usr/bin/bsdtar; \
    test -x /usr/bin/xmlstarlet; \
    test -x /bin/busybox; \
    postgres --version | grep -q ' 19\.0'; \
    initdb --version | grep -q ' 19\.0'; \
    python3 --version | grep -q ' 3\.14\.11'; \
    pip3 --version | grep -q ' 26\.2\.1'; \
    php -v | grep -q ' 8\.5\.14'; \
    php83 -v | grep -q ' 8\.3\.38'; \
    php -m | grep -qi '^pdo_mysql$'; \
    php -m | grep -qi '^pdo_pgsql$'; \
    php83 -m | grep -qi '^pdo_mysql$'; \
    php83 -m | grep -qi '^pdo_pgsql$'; \
    composer --version | grep -q ' 2\.11\.4'; \
    mariadbd --version | grep -q '11\.8\.10'; \
    mariadb-admin --version | grep -q '11\.8\.10'; \
    nginx -v 2>&1 | grep -q '1\.30\.9'; \
    node --version | grep -q '^v26\.15\.1$'; \
    npm --version | grep -q '^12\.2\.3$'; \
    bash --version | grep -q '5\.3\.9'; \
    git --version | grep -q '2\.56\.1'; \
    adb --version | grep -q '37\.0\.0'; \
    jq --version | grep -q '1\.8\.2'; \
    vim --version | grep -q 'VIM - Vi IMproved 9\.2'; \
    htop --version | grep -q '3\.5\.3'; \
    ncdu --version | grep -q 'ncdu 1\.22'; \
    nmap --version | grep -q 'Nmap version 7\.992'; \
    tcpdump --version 2>&1 | grep -q 'tcpdump version 4\.99\.7'; \
    rg --version | grep -q 'ripgrep 16\.0\.0'; \
    fd --version | grep -q 'fd 10\.5\.1'; \
    yq --version | grep -q 'v4\.54\.1'; \
    bsdtar --version | grep -q 'bsdtar 3\.8\.11'; \
    xmlstarlet --version 2>&1 | grep -q '1\.7\.0'; \
    test -x /sbin/openrc-run; \
    test -x /sbin/mke2fs; \
    test -x /usr/local/bin/wmb-agent; \
    test -x /usr/local/sbin/wmb-data-layout; \
    mkdir -p /etc/runlevels/sysinit /etc/runlevels/boot /etc/runlevels/default /etc/runlevels/shutdown; \
    ln -sf /etc/init.d/devfs /etc/runlevels/sysinit/devfs; \
    ln -sf /etc/init.d/dmesg /etc/runlevels/sysinit/dmesg; \
    ln -sf /etc/init.d/procfs /etc/runlevels/sysinit/procfs; \
    ln -sf /etc/init.d/sysfs /etc/runlevels/sysinit/sysfs; \
    ln -sf /etc/init.d/bootmisc /etc/runlevels/boot/bootmisc; \
    ln -sf /etc/init.d/hostname /etc/runlevels/boot/hostname; \
    ln -sf /etc/init.d/sysctl /etc/runlevels/boot/sysctl; \
    ln -sf /etc/init.d/seedrng /etc/runlevels/boot/seedrng; \
    test -x /usr/local/sbin/wmb-fast-boot; \
    test -x /usr/local/sbin/wmb-clean-shutdown; \
    test -x /usr/local/sbin/wmb-wait-openrc; \
    test -x /usr/local/sbin/rc-service; \
    test -f /etc/inittab; \
    grep -q wmb-fast-boot /etc/inittab; \
    chmod 0755 /usr/local/sbin/wmb-guest-setup /usr/local/sbin/wmb-data-layout /usr/local/sbin/wmb-fast-boot /usr/local/sbin/wmb-clean-shutdown /usr/local/sbin/wmb-wait-openrc /usr/local/sbin/rc-service /etc/init.d/wmb-guest /etc/init.d/wmb-agent /usr/local/bin/wmb-agent; \
    mkdir -p /var/lib/wizard /tmp /var/tmp; \
    chmod 0755 /var/lib/wizard; \
    chmod 1777 /tmp /var/tmp; \
    printf 'rootfs=%s\nalpine=3.25.1\narch=aarch64\npostgresql=19.0-r1\npgvector=0.8.7-r0\npython3=3.14.11-r0\nphp=8.5.14-r0\nphp83=8.3.38-r0\ncomposer=2.11.4-r0\nmariadb=11.8.10-r0\nnginx=1.30.9-r0\nnode=26.15.1-r0\nnpm=12.2.3-r0\n' "$ROOTFS_VERSION" > /etc/wizard-build-info
