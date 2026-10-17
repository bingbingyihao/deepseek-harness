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
