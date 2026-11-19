#!/bin/bash

# 默认值（可通过环境变量覆盖）
NGINX_ROOT="${NGINX_ROOT:-/usr/share/nginx/html}"
CERT_DIR="/etc/nginx/ssl"
KEY_FILE="$CERT_DIR/bingbingyihao.cn.key"
PEM_FILE="$CERT_DIR/bingbingyihao.cn.pem"

# 证书源路径（相对于脚本所在目录的上级 ssl/ 目录）
SOURCE_CERT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)/ssl"
SOURCE_KEY="$SOURCE_CERT_DIR/bingbingyihao.cn.key"
SOURCE_PEM="$SOURCE_CERT_DIR/bingbingyihao.cn.pem"

echo "⚙️ 正在配置 Nginx 支持 HTTPS..."

# 创建 Nginx 根目录
if [ -e "$NGINX_ROOT" ] && [ ! -d "$NGINX_ROOT" ]; then
    echo "❌ $NGINX_ROOT 存在但不是目录，正在删除..."
    sudo rm -f "$NGINX_ROOT"
fi

if [ ! -d "$NGINX_ROOT" ]; then
    echo "📁 创建 Nginx 静态目录: $NGINX_ROOT"
    sudo mkdir -p "$NGINX_ROOT"
    sudo chown -R $(whoami):$(whoami) "$NGINX_ROOT"
fi

# 检查并复制证书文件
echo "🔐 正在检查本地证书文件..."
if [ ! -f "$SOURCE_KEY" ]; then
    echo "❌ 私钥文件不存在: $SOURCE_KEY"
    echo "   请确认文件位于: ../ssl/bingbingyihao.cn.key"
    exit 1
fi

if [ ! -f "$SOURCE_PEM" ]; then
    echo "❌ 证书文件不存在: $SOURCE_PEM"
    echo "   请确认文件位于: ../ssl/bingbingyihao.cn.pem"
    exit 1
fi

# 创建目标证书目录并复制文件
sudo mkdir -p "$CERT_DIR"
echo "✅ 发现证书文件，正在安装到 $CERT_DIR..."
sudo cp "$SOURCE_KEY" "$KEY_FILE"
sudo cp "$SOURCE_PEM" "$PEM_FILE"
sudo chmod 600 "$KEY_FILE" "$PEM_FILE"
sudo chown root:root "$KEY_FILE" "$PEM_FILE"
echo "✅ 证书已成功部署到系统目录"

# 写入 Nginx 配置（HTTPS + HTTP 跳转）
sudo tee /etc/nginx/nginx.conf > /dev/null << EOF
user  nginx;
worker_processes  auto;

error_log  /var/log/nginx/error.log notice;
pid        /run/nginx.pid;

events {
    worker_connections  1024;
}

http {
    include       /etc/nginx/mime.types;
    default_type  application/octet-stream;

    log_format  main  '\$remote_addr - \$remote_user [\$time_local] "\$request" '
                      '\$status \$body_bytes_sent "\$http_referer" '
                      '"\$http_user_agent" "\$http_x_forwarded_for"';

    access_log  /var/log/nginx/access.log  main;

    sendfile        on;
    keepalive_timeout  65;
    # 关闭 Nagle 算法：SSE 增量帧都是几十字节的小包，配合对端 delayed ACK 会产生约 40ms 的
    # 粘滞延迟，表现为「一个字一个字往外蹦」。
    tcp_nodelay     on;

    # Gzip 压缩优化（注意：text/event-stream 绝不能加入 gzip_types，压缩器必须攒够数据块
    # 才能输出，会把流式响应整体吃掉；SSE location 内已显式 gzip off）
    gzip  on;
    gzip_types text/plain application/json application/javascript text/css;

    # 请求频率限制
    limit_req_zone \$binary_remote_addr zone=frontend:10m rate=10r/s;

    # ========== HTTP Server (自动跳转到 HTTPS) ==========
    server {
        listen 80;
        server_name bingbingyihao.cn www.bingbingyihao.cn;

        # 强制跳转 HTTPS
        return 301 https://\$host\$request_uri;
    }

    # ========== HTTPS Server ==========
    server {
        listen 443 ssl http2;
        server_name bingbingyihao.cn www.bingbingyihao.cn;

        root /usr/share/nginx/html/frontend;
        index index.html;

        client_max_body_size 5M;

        # SSL 证书配置
        ssl_certificate      $PEM_FILE;
        ssl_certificate_key  $KEY_FILE;

        # 安全设置
        ssl_protocols TLSv1.2 TLSv1.3;
        ssl_ciphers ECDHE-RSA-AES256-GCM-SHA512:DHE-RSA-AES256-GCM-SHA512:ECDHE-RSA-AES256-GCM-SHA384;
        ssl_prefer_server_ciphers off;
        ssl_session_cache shared:SSL:10m;
        ssl_session_timeout 10m;

        # HSTS 安全头（建议开启）
        add_header Strict-Transport-Security "max-age=63072000; includeSubDomains; preload" always;
        # X-Frame-Options 用 SAMEORIGIN 而不是 DENY：与 HTTP 版、Docker 版保持同一口径，
        # 将来若需要把某个页面嵌入本域内的 iframe（如文件预览）不至于直接被拦掉。
        add_header X-Frame-Options        "SAMEORIGIN" always;
        add_header X-Content-Type-Options "nosniff" always;
        add_header Content-Security-Policy "frame-ancestors 'self'" always;
        add_header Referrer-Policy        "strict-origin-when-cross-origin" always;
        # 注：不再设置 X-XSS-Protection。现代浏览器已移除 XSS Auditor，该头只剩两种后果：
        # 老浏览器上误报拦截正常内容，或给出一层「以为有保护」的错觉——防护应靠 CSP 与转义。

        location / {
            try_files \$uri \$uri/ /index.html;
            limit_req zone=frontend burst=20 nodelay;
        }

        # ========== SSE 流式对话（正则 location 优先级高于前缀 location）==========
        #
        # 覆盖 POST /api/v1/sessions/{id}/messages 与 GET /api/v1/sessions/{id}/messages/resume，
        # 两者都是 text/event-stream。正则精确锚定，不影响 /messages/stop、/messages/current、
        # /messages/tool-decisions 等普通 JSON 接口。
        #
        # 关键：nginx 默认 proxy_buffering on，会把上游响应先攒进 4k/8k 缓冲区，攒满或上游
        # 断连才吐给客户端 —— SSE 单帧仅几十字节，攒满 4k 需要几百帧，客户端于是
        # 「停一下、哗地出一段、再停一下」。必须 off。
        location ~ ^/api/v1/sessions/[^/]+/messages(/resume)?\$ {
            proxy_pass http://localhost:8080;
            proxy_http_version 1.1;
            # 空 Connection 让 nginx 与上游复用长连接（默认 http/1.0 会 close）
            proxy_set_header Connection "";
            proxy_set_header Host \$host;
            proxy_set_header X-Real-IP \$remote_addr;
            proxy_set_header X-Forwarded-For \$proxy_add_x_forwarded_for;
            proxy_set_header X-Forwarded-Proto \$scheme;

            # 关闭响应缓冲与缓存：事件产生即透传，这是「不卡顿」的核心
            proxy_buffering off;
            proxy_cache off;
            # 注意：X-Accel-Buffering 是「响应头」（由上游设置、nginx 读取），
            # 用 proxy_set_header 发请求头给后端是无效的；后端已在 SSE 响应上主动设置了该头。

            # 关闭压缩：压缩需攒够数据块，会直接破坏流式效果
            gzip off;

            # SSE 可能长时间无数据（模型思考、工具执行），默认 proxy_read_timeout 60s 会掐断；
            # 后端有 15s 心跳保活，这里仍放大到 1h 更稳妥。
            proxy_read_timeout 3600s;
            proxy_send_timeout 3600s;
        }

        location /api/ {
            proxy_pass http://localhost:8080/api/;
            proxy_set_header Host \$host;
            proxy_set_header X-Real-IP \$remote_addr;
            proxy_set_header X-Forwarded-For \$proxy_add_x_forwarded_for;
            proxy_set_header X-Forwarded-Proto \$scheme;
        }
    }
}
EOF

# 测试并重启 Nginx
echo "🔄 正在测试 Nginx 配置..."
sudo nginx -t
if [ $? -eq 0 ]; then
    echo "✅ 配置正确，正在重启 Nginx..."
    sudo systemctl restart nginx
    echo "✅ Nginx 已成功重启，HTTPS 服务启动！"
    echo "🌐 访问站点: https://bingbingyihao.cn"
else
    echo "❌ Nginx 配置错误，请检查 /etc/nginx/nginx.conf"
    exit 1
fi
