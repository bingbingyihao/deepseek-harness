package com.deepseek.harness.business.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 命令脱敏：目标是「宁可多遮挡」，绝不能漏掉真实口令。 */
class CommandMaskTest {

    @Test
    @DisplayName("mysql -p 后的口令被遮挡")
    void maskMysqlPassword() {
        assertEquals(
                "mysql -uroot -p*** -e 'show databases'",
                CommandMask.mask("mysql -uroot -pP@ssw0rd -e 'show databases'"));
    }

    @Test
    @DisplayName("--password= 形式的取值被遮挡")
    void maskLongPasswordOption() {
        String masked = CommandMask.mask("tool --password=Secr3tValue --verbose");
        assertTrue(masked.contains("--password=***"), masked);
        assertFalse(masked.contains("Secr3tValue"), masked);
    }

    @Test
    @DisplayName("Bearer token 被遮挡")
    void maskBearerToken() {
        String masked =
                CommandMask.mask("curl -H 'Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.abc' https://api.example.com");
        assertFalse(masked.contains("eyJhbGciOiJIUzI1NiJ9"), masked);
        assertTrue(masked.contains("***"), masked);
    }

    @Test
    @DisplayName("环境变量赋值中的 secret/token 被遮挡")
    void maskEnvAssignment() {
        String masked = CommandMask.mask("export AWS_SECRET_ACCESS_KEY=abcd1234efgh && ./deploy.sh");
        assertFalse(masked.contains("abcd1234efgh"), masked);
    }

    @Test
    @DisplayName("AWS Access Key ID 被遮挡")
    void maskAkiaKey() {
        String masked = CommandMask.mask("aws configure set aws_access_key_id AKIAIOSFODNN7EXAMPLE");
        assertFalse(masked.contains("AKIAIOSFODNN7EXAMPLE"), masked);
    }

    @Test
    @DisplayName("curl -u user:pass 的密码被遮挡")
    void maskCurlUser() {
        String masked = CommandMask.mask("curl -u admin:Hunter2 https://internal/api");
        assertFalse(masked.contains("Hunter2"), masked);
        assertTrue(masked.contains("admin:"), masked);
    }

    @Test
    @DisplayName("普通命令不被破坏")
    void doesNotMangleNormalCommands() {
        String normal = "systemctl restart nginx";
        assertEquals(normal, CommandMask.mask(normal));
        assertEquals("ls -la /etc", CommandMask.mask("ls -la /etc"));
    }

    @Test
    @DisplayName("空/null 安全")
    void nullSafe() {
        assertEquals(null, CommandMask.mask(null));
        assertEquals("", CommandMask.mask(""));
        assertFalse(CommandMask.containsSecret(null));
    }

    @Test
    @DisplayName("containsSecret 能识别含凭据的命令")
    void containsSecretDetection() {
        assertTrue(CommandMask.containsSecret("mysql -uroot -p123456"));
        assertTrue(CommandMask.containsSecret("curl -H 'Authorization: Bearer xyz'"));
        assertFalse(CommandMask.containsSecret("df -h"));
    }
}
