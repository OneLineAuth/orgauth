#!/usr/bin/env bash
# 修 CentOS 7 EOL 源 → 阿里云 vault 镜像
set -uo pipefail
pkill -9 -f 'bash /root/install.sh' 2>/dev/null
pkill -9 yum 2>/dev/null
rm -f /var/run/yum.pid

echo '7.9.2009' > /etc/yum/vars/releasever
cd /etc/yum.repos.d || exit 1
for f in CentOS-Base.repo CentOS-Updates.repo CentOS-Extras.repo CentOS-CR.repo; do
  [ -f "$f" ] || continue
  cp -n "$f" "$f.bak" 2>/dev/null
  sed -i -e 's|^mirrorlist=|#mirrorlist=|' \
         -e 's|^#baseurl=http://mirror.centos.org|baseurl=http://mirrors.aliyun.com|' \
         -e 's|/centos/\$releasever|/centos-vault/$releasever|' "$f"
done
echo '--- 生效的 baseurl ---'
grep -h '^baseurl' CentOS-*.repo | head -5
echo '--- 测试 makecache（60s 超时）---'
timeout 60 yum -q makecache && echo REPO_OK || echo REPO_FAIL
