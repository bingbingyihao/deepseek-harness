package com.deepseek.harness.business.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 远程命令风险分级：重点是复合命令拆段取最高级与禁止规则。 */
class RemoteRiskTest {

    @Test
    @DisplayName("只读命令判为 read")
    void readCommands() {
        assertEquals(RemoteRisk.READ, RemoteRisk.levelOf("ls -la /etc/nginx"));
        assertEquals(RemoteRisk.READ, RemoteRisk.levelOf("df -h"));
        assertEquals(RemoteRisk.READ, RemoteRisk.levelOf("systemctl status nginx"));
        assertEquals(RemoteRisk.READ, RemoteRisk.levelOf("docker ps"));
        assertEquals(RemoteRisk.READ, RemoteRisk.levelOf("tail -n 200 /var/log/nginx/error.log"));
    }

    @Test
    @DisplayName("变更命令判为 change")
    void changeCommands() {
        assertEquals(RemoteRisk.CHANGE, RemoteRisk.levelOf("systemctl restart nginx"));
        assertEquals(RemoteRisk.CHANGE, RemoteRisk.levelOf("apt install -y nginx"));
        assertEquals(RemoteRisk.CHANGE, RemoteRisk.levelOf("cp /opt/app/conf.yml /opt/app/conf.yml.bak"));
        assertEquals(RemoteRisk.CHANGE, RemoteRisk.levelOf("docker compose up -d"));
    }

    @Test
    @DisplayName("写系统配置目录 /etc 判为 dangerous（比普通变更更高警戒）")
    void writeToSystemDirIsDangerous() {
        assertEquals(RemoteRisk.DANGEROUS, RemoteRisk.levelOf("cp /etc/app.conf /etc/app.conf.bak"));
        assertEquals(RemoteRisk.DANGEROUS, RemoteRisk.levelOf("echo x > /etc/sysctl.conf"));
    }

    @Test
    @DisplayName("高危命令判为 dangerous")
    void dangerousCommands() {
        assertEquals(RemoteRisk.DANGEROUS, RemoteRisk.levelOf("vi /etc/ssh/sshd_config"));
        assertEquals(RemoteRisk.DANGEROUS, RemoteRisk.levelOf("sudo systemctl restart nginx"));
        assertEquals(RemoteRisk.DANGEROUS, RemoteRisk.levelOf("userdel olduser"));
        assertEquals(RemoteRisk.DANGEROUS, RemoteRisk.levelOf("reboot"));
    }

    @Test
    @DisplayName("复合命令按最高风险段定级——不能只看开头")
    void compoundCommandTakesHighestRisk() {
        // 开头是只读的 ls，但后面改了配置并重启服务
        String command = "ls -la /etc/nginx && cp app.conf app.conf.bak && systemctl restart nginx";
        assertEquals(RemoteRisk.CHANGE, RemoteRisk.levelOf(command));

        // 开头 echo 是只读，分号后面是危险操作
        assertEquals(RemoteRisk.DANGEROUS, RemoteRisk.levelOf("echo ok; sudo rm -rf /data/old"));

        // 管道连接的也算整条
        assertEquals(RemoteRisk.DANGEROUS, RemoteRisk.levelOf("cat f | sudo tee /etc/passwd"));
    }

    @Test
    @DisplayName("禁止规则：不可绕过的毁灭性命令")
    void blockedCommands() {
        assertTrue(RemoteRisk.isBlocked("rm -rf /"));
        assertTrue(RemoteRisk.isBlocked("rm -rf /*"));
        assertTrue(RemoteRisk.isBlocked("mkfs.ext4 /dev/sdb1"));
        assertTrue(RemoteRisk.isBlocked("dd if=/dev/zero of=/dev/sda"));
        assertTrue(RemoteRisk.isBlocked(":(){ :|:& };:"));
        assertFalse(RemoteRisk.isBlocked("ls -la"));
        assertFalse(RemoteRisk.isBlocked("rm -rf /tmp/build-cache"));
    }

    @Test
    @DisplayName("复合命令里夹带的禁止操作同样被拦")
    void blockedInsideCompound() {
        assertTrue(RemoteRisk.isBlocked("echo start; rm -rf /"));
    }

    @Test
    @DisplayName("命令拆段：支持 ; && || | 与换行")
    void splitSegments() {
        assertEquals(List.of("ls", "df -h"), RemoteRisk.splitSegments("ls; df -h"));
        assertEquals(List.of("a", "b", "c"), RemoteRisk.splitSegments("a && b || c"));
        assertEquals(List.of("a", "b"), RemoteRisk.splitSegments("a\nb"));
        // 空段被丢弃
        assertEquals(List.of("ls"), RemoteRisk.splitSegments("ls ;; "));
    }

    @Test
    @DisplayName("未知命令保守按 change 处理（不当作只读放行）")
    void unknownCommandIsChange() {
        assertEquals(RemoteRisk.CHANGE, RemoteRisk.levelOf("someweirdtool --do-magic"));
    }

    @Test
    @DisplayName("带路径前缀的命令仍能识别为只读")
    void commandWithAbsolutePath() {
        assertEquals(RemoteRisk.READ, RemoteRisk.levelOf("/usr/bin/ls -la"));
    }

    @Test
    @DisplayName("空命令按只读处理（不 panic）")
    void blankCommand() {
        assertEquals(RemoteRisk.READ, RemoteRisk.levelOf(""));
        assertEquals(RemoteRisk.READ, RemoteRisk.levelOf(null));
        assertFalse(RemoteRisk.isBlocked(null));
    }

    @Test
    @DisplayName("只读命令查看敏感路径仍判为只读——否则审批噪音会大到不可用")
    void readOnlyIntentOnSensitivePathStaysRead() {
        assertEquals(RemoteRisk.READ, RemoteRisk.levelOf("ls -la /etc/nginx"));
        assertEquals(RemoteRisk.READ, RemoteRisk.levelOf("cat /etc/ssh/sshd_config"));
        assertEquals(RemoteRisk.READ, RemoteRisk.levelOf("tail -n 100 /etc/passwd"));
        // 但只看 + 重定向就不再只读
        assertEquals(RemoteRisk.DANGEROUS, RemoteRisk.levelOf("cat /etc/passwd > /tmp/x"));
    }

    @Test
    @DisplayName("只读命令的参数带写操作时不能判为只读——它们的破坏力全在参数里")
    void readCommandWithWriteArgsIsNotRead() {
        // find：-delete / -exec 是删除与任意命令执行
        assertNotEquals(RemoteRisk.READ, RemoteRisk.levelOf("find /data -name '*.log' -delete"));
        assertNotEquals(RemoteRisk.READ, RemoteRisk.levelOf("find /var/log -exec rm {} \\;"));
        // sed：-i 就地改写
        assertNotEquals(RemoteRisk.READ, RemoteRisk.levelOf("sed -i 's/a/b/' /opt/app/conf.yml"));
        assertNotEquals(RemoteRisk.READ, RemoteRisk.levelOf("sed -i.bak 's/80/8080/' /etc/nginx/nginx.conf"));
        // 定时任务清空
        assertEquals(RemoteRisk.DANGEROUS, RemoteRisk.levelOf("crontab -r"));
        // git 历史改写与推送
        assertNotEquals(RemoteRisk.READ, RemoteRisk.levelOf("git reset --hard HEAD~5"));
        assertNotEquals(RemoteRisk.READ, RemoteRisk.levelOf("git push origin master"));
        // 数据库/缓存客户端自带写能力
        assertNotEquals(RemoteRisk.READ, RemoteRisk.levelOf("mysql -e 'DROP DATABASE prod'"));
        assertEquals(RemoteRisk.DANGEROUS, RemoteRisk.levelOf("redis-cli flushall"));
        // systemd / docker 的子命令里带屏蔽与清理
        assertEquals(RemoteRisk.DANGEROUS, RemoteRisk.levelOf("systemctl mask nginx"));
        assertNotEquals(RemoteRisk.READ, RemoteRisk.levelOf("docker container prune -f"));
        // 解释器 -c / -e 可执行任意代码
        assertNotEquals(RemoteRisk.READ, RemoteRisk.levelOf("python3 -c \"import shutil;shutil.rmtree('/data')\""));
    }

    @Test
    @DisplayName("真正的只读命令仍判为只读——修正不能把审批噪音放大")
    void plainReadCommandsStayRead() {
        assertEquals(RemoteRisk.READ, RemoteRisk.levelOf("ls -la /var/log"));
        assertEquals(RemoteRisk.READ, RemoteRisk.levelOf("find /data -name '*.log'"));
        assertEquals(RemoteRisk.READ, RemoteRisk.levelOf("docker ps"));
        assertEquals(RemoteRisk.READ, RemoteRisk.levelOf("docker logs --tail 100 app"));
        assertEquals(RemoteRisk.READ, RemoteRisk.levelOf("systemctl status nginx"));
        assertEquals(RemoteRisk.READ, RemoteRisk.levelOf("git log --oneline -20"));
        assertEquals(RemoteRisk.READ, RemoteRisk.levelOf("git status"));
        assertEquals(RemoteRisk.READ, RemoteRisk.levelOf("ps aux"));
        assertEquals(RemoteRisk.READ, RemoteRisk.levelOf("tail -n 200 /var/log/nginx/error.log"));
        assertEquals(RemoteRisk.READ, RemoteRisk.levelOf("cat /etc/nginx/nginx.conf"));
    }

    @Test
    @DisplayName("禁止规则优先于只读意图：夹在只读命令参数里的毁灭性操作也拦得住")
    void blockedWinsOverReadOnlyIntent() {
        // awk 的 system() 里跑 rm -rf /：首词 awk 在只读表，若不先做禁止判定就会被短路成只读
        assertEquals(RemoteRisk.BLOCKED, RemoteRisk.levelOf("awk 'BEGIN{system(\"rm -rf /\")}'"));
        // find -delete 是删除操作，但不属于「禁止规则」，应判为高危而非只读
        assertEquals(RemoteRisk.DANGEROUS, RemoteRisk.levelOf("find /data -delete -name x"));
    }

    @Test
    @DisplayName("风险标签与严格审核判定")
    void labels() {
        assertEquals("只读", RemoteRisk.labelOf(RemoteRisk.READ));
        assertEquals("变更", RemoteRisk.labelOf(RemoteRisk.CHANGE));
        assertEquals("高危", RemoteRisk.labelOf(RemoteRisk.DANGEROUS));
        assertEquals("禁止", RemoteRisk.labelOf(RemoteRisk.BLOCKED));
        assertFalse(RemoteRisk.needsStrictReview(RemoteRisk.READ));
        assertTrue(RemoteRisk.needsStrictReview(RemoteRisk.CHANGE));
        assertTrue(RemoteRisk.needsStrictReview(RemoteRisk.DANGEROUS));
    }
}
