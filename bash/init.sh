# 新增用户 jack
useradd jack
passwd jack

# 安装 unzip
yum -y install unzip

# 安装 dos2unix
yum -y install dos2unix

# 解压
unzip deepseek-harness.zip

# 进入脚本目录
cd deepseek-harness/bash

# 转一下文件
dos2unix install.sh
dos2unix start_backend.sh
dos2unix start_front.sh
dos2unix stop.sh
dos2unix nginx_mod.sh
dos2unix nginx_mod_https.sh
dos2unix sync_nginx.sh
dos2unix enable_maintenance.sh
dos2unix disable_maintenance.sh
dos2unix maven_init.sh

cd ../config

dos2unix init_config_yml.sh
dos2unix init_config_sh.sh
dos2unix init_config_ssl.sh
