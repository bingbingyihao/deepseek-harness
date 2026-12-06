package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.business.dao.RemoteServerMapper;
import com.deepseek.harness.business.pojo.dto.RemoteServerSaveDTO;
import com.deepseek.harness.business.pojo.entity.RemoteServer;
import com.deepseek.harness.common.BizException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/**
 * 「清除已保存密码」与「填写新密码」同时出现时的语义测试。
 *
 * <p>为什么值得单独测：这两件事在界面上是两个控件，很容易同时为真。原来的实现让
 * {@code clearPassword} 优先，于是新密码被静默丢弃、库里密码变成空串，紧接着
 * {@code validateAuth} 报「密码认证需要填写密码」——用户刚填过密码却被告知没填，
 * 报错指向一个他明明已经填过的字段。这类「编辑语义反直觉」的缺陷不抛栈、不写错误日志，
 * 只有真正走一遍保存才看得见，所以用单测把优先级钉住。
 */
class RemoteServerServicePasswordTest {

    private static final String OLD_SECRET = "old-secret";

    private RemoteServerMapper mapper;
    private RemoteServerService service;
    private CryptoService crypto;

    @BeforeEach
    void setUp() {
        mapper = Mockito.mock(RemoteServerMapper.class);
        // 显式给主密钥：否则 CryptoService 会去数据目录/用户主目录找密钥文件，
        // 单测就会在跑测试的机器上留下一个 .secret.key
        HarnessProperties props = new HarnessProperties();
        props.setCryptoKey("unit-test-key-not-for-production");
        crypto = new CryptoService(props);
        service = new RemoteServerService(mapper, crypto);
    }

    private RemoteServer existing(String cipher) {
        RemoteServer server = new RemoteServer();
        server.setId(1L);
        server.setName("prod-web");
        server.setHost("10.0.0.5");
        server.setPort(22);
        server.setUsername("deploy");
        server.setAuthType(RemoteServerService.AUTH_PASSWORD);
        server.setPasswordCipher(cipher);
        server.setEnabled(1);
        return server;
    }

    private RemoteServerSaveDTO dto(String password, Boolean clearPassword) {
        RemoteServerSaveDTO dto = new RemoteServerSaveDTO();
        dto.setPassword(password);
        dto.setClearPassword(clearPassword);
        return dto;
    }

    @Test
    @DisplayName("既勾清除又填新密码：按新密码保存，而不是清空后报「未填写密码」")
    void clearAndNewPasswordTogetherKeepsNewPassword() {
        RemoteServer server = existing(crypto.encrypt(OLD_SECRET));
        Mockito.when(mapper.selectById(1L)).thenReturn(server);

        service.update(1L, dto("new-secret", true), null);

        String saved = server.getPasswordCipher();
        assertNotEquals("", saved, "本次请求带了新密码，不应把已保存的密码清空");
        assertEquals("new-secret", crypto.decrypt(saved), "库里应存这次提交的新密码");
    }

    @Test
    @DisplayName("只勾清除、不填密码：真的清空（私钥认证下这是正常操作）")
    void clearWithoutNewPasswordWipesIt() {
        RemoteServer server = existing("");
        server.setAuthType(RemoteServerService.AUTH_KEY);
        server.setKeyPath("/home/deploy/.ssh/id_rsa");
        Mockito.when(mapper.selectById(1L)).thenReturn(server);

        service.update(1L, dto(null, true), null);

        assertEquals("", server.getPasswordCipher());
    }

    @Test
    @DisplayName("密码认证下既不填新密码又勾清除：拒绝，且不落库")
    void clearWithoutNewPasswordUnderPasswordAuthIsRejected() {
        RemoteServer server = existing(crypto.encrypt(OLD_SECRET));
        Mockito.when(mapper.selectById(1L)).thenReturn(server);

        BizException ex = assertThrows(BizException.class, () -> service.update(1L, dto(null, true), null));

        assertTrue(ex.getMessage().contains("密码"), "报错应明确指向密码字段，而不是让人去猜哪里没填: " + ex.getMessage());
        // 关键：校验失败必须一条 UPDATE 都没发出去，否则库里就成了「密码为空」的坏配置
        // updateById 有 (T) 与 (Collection<T>) 两个重载，这里必须指明类型，否则 Mockito.any() 有歧义
        Mockito.verify(mapper, Mockito.never()).updateById(Mockito.any(RemoteServer.class));
        Mockito.verify(mapper, Mockito.never()).update(Mockito.any(), Mockito.any());
    }

    @Test
    @DisplayName("既不填也不清：保持原密码不变")
    void blankPasswordKeepsExisting() {
        String oldCipher = crypto.encrypt(OLD_SECRET);
        RemoteServer server = existing(oldCipher);
        Mockito.when(mapper.selectById(1L)).thenReturn(server);

        service.update(1L, dto("", false), null);

        assertEquals(oldCipher, server.getPasswordCipher(), "留空表示保持原值");
    }
}
