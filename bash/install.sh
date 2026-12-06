# 安装mysql
yum -y install mysql mysql-server

# 查看mysql的状态
service mysqld status

# 开启mysql服务
systemctl start  mysqld.service

# 查看mysql的状态
service mysqld status

# 执行sql语句，更改用户的密码与远程连接设置
mysql -u root -e "ALTER USER USER() IDENTIFIED BY 'xxx'; flush privileges;"


# 初始化数据库
# 1. 创建数据库（可选）
mysql -u root -p -e "CREATE DATABASE IF NOT EXISTS deepseek_harness;"

# 2. 导入 SQL 文件到 deepseek_harness
mysql -u root -p deepseek_harness < ../backend/doc/schema.sql


# 安装jdk
yum install -y java-17-openjdk-devel.x86_64


# 安装nodejs
yum -y install nodejs
npm config set registry https://registry.npmmirror.com


# 安装redis
# 本项目强依赖 Redis：限流令牌桶（跨实例共享 + 重启不清零）与登录会话存储都靠它。
# 缺了它后端仍能启动，但登录类接口会 fail-closed 直接 503，且「登出 / 强制下线」不生效。
yum -y install redis
systemctl enable redis
systemctl start redis
systemctl status redis

# 设置访问密码并验证连通性
# 单独成脚本而不是写在这里：install.sh 只负责「装」，redis_init.sh 负责「配 + 验证」，
# 改口令时重跑后者即可，不必重新装一遍。
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
if [ -f "$SCRIPT_DIR/redis_init.sh" ]; then
    dos2unix "$SCRIPT_DIR/redis_init.sh" 2>/dev/null
    bash "$SCRIPT_DIR/redis_init.sh"
else
    echo "⚠️  未找到 redis_init.sh，请手动设置 requirepass 后执行 systemctl restart redis"
fi

# 安装 maven
tar -zxf apache-maven-3.9.3-bin.tar.gz -C /opt

# 配置环境变量（追加到 /etc/profile）
echo 'export MAVEN_HOME=/opt/apache-maven-3.9.3' >> ~/.bashrc
echo 'export PATH=$MAVEN_HOME/bin:$PATH' >> ~/.bashrc
source ~/.bashrc

mvn -version
sed -i '/<mirrors>/a \
    <mirror>\
        <id>aliyunmaven</id>\
        <mirrorOf>*</mirrorOf>\
        <name>Aliyun Maven</name>\
        <url>https://maven.aliyun.com/repository/public</url>\
    </mirror>' /opt/apache-maven-3.9.3/conf/settings.xml


# 安装 nginx
yum install nginx -y
systemctl enable nginx
systemctl start nginx
systemctl status nginx

echo "执行完该命令后手动在终端执行：source ~/.bashrc"
