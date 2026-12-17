#!/usr/bin/env bash
# 彻底重写 CentOS 7 源为阿里云 vault，硬编码版本号，不动全局 releasever
set -uo pipefail
rm -f /etc/yum/vars/releasever
for r in docker-ce epel ceph; do
  [ -f "/etc/yum.repos.d/$r.repo" ] && mv -f "/etc/yum.repos.d/$r.repo" "/root/${r}.repo.disabled"
done

cat > /etc/yum.repos.d/CentOS-Base.repo <<'EOF'
[base]
name=CentOS-7.9.2009 - Base
baseurl=http://mirrors.aliyun.com/centos-vault/7.9.2009/os/$basearch/
gpgcheck=0
enabled=1

[updates]
name=CentOS-7.9.2009 - Updates
baseurl=http://mirrors.aliyun.com/centos-vault/7.9.2009/updates/$basearch/
gpgcheck=0
enabled=1

[extras]
name=CentOS-7.9.2009 - Extras
baseurl=http://mirrors.aliyun.com/centos-vault/7.9.2009/extras/$basearch/
gpgcheck=0
enabled=1

[centosplus]
name=CentOS-7.9.2009 - Plus
baseurl=http://mirrors.aliyun.com/centos-vault/7.9.2009/centosplus/$basearch/
gpgcheck=0
enabled=0
EOF

rm -f /etc/yum.repos.d/CentOS-{CR,Debuginfo,Vault,Media,Source,fasttrack}.repo 2>/dev/null

echo '--- 测试 ---'
timeout 90 yum -q makecache && echo REPO_OK || { echo REPO_FAIL; timeout 30 curl -sI http://mirrors.aliyun.com/centos-vault/7.9.2009/os/x86_64/repodata/repomd.xml | head -1; }
