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


# 安装 maven（手动安装 3.9.3，yum 源版本 3.6.2 过低）
MAVEN_VERSION=3.9.3
MAVEN_HOME=/opt/apache-maven-${MAVEN_VERSION}
curl -fL -o /tmp/apache-maven-${MAVEN_VERSION}-bin.tar.gz \
    https://archive.apache.org/dist/maven/maven-3/${MAVEN_VERSION}/binaries/apache-maven-${MAVEN_VERSION}-bin.tar.gz
tar -zxf /tmp/apache-maven-${MAVEN_VERSION}-bin.tar.gz -C /opt
rm -f /tmp/apache-maven-${MAVEN_VERSION}-bin.tar.gz

# 配置 maven 环境变量
cat > /etc/profile.d/maven.sh <<EOF
export MAVEN_HOME=${MAVEN_HOME}
export PATH=\${MAVEN_HOME}/bin:\${PATH}
EOF
chmod +x /etc/profile.d/maven.sh
source /etc/profile.d/maven.sh

mvn -version
sed -i '/<mirrors>/a \
    <mirror>\
        <id>aliyunmaven</id>\
        <mirrorOf>*</mirrorOf>\
        <name>Aliyun Maven</name>\
        <url>https://maven.aliyun.com/repository/public</url>\
    </mirror>' ${MAVEN_HOME}/conf/settings.xml


# 安装 nginx
yum install nginx -y
systemctl enable nginx
systemctl start nginx
systemctl status nginx
