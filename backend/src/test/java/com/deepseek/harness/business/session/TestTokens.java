package com.deepseek.harness.business.session;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.business.service.TokenService;

/**
 * 测试辅助：用固定密钥构造 {@link TokenService}。
 *
 * <p>为什么需要它：{@code TokenService} 的签名密钥现在来自 {@link SessionSecretResolver}，
 * 而 resolver 在「什么都没配」时会去写数据目录的密钥文件——单测不该碰用户磁盘。
 * 这里给一个固定 {@code session-secret}，让密钥来源确定、可重复。
 */
public final class TestTokens {

    private TestTokens() {}

    /** 测试用固定密钥（与生产无关，仅保证同一测试内签发/校验一致）。 */
    public static final String TEST_SECRET = "unit-test-session-secret";

    /** 构造一个用固定密钥的 props。 */
    public static HarnessProperties props(String secret) {
        HarnessProperties props = new HarnessProperties();
        props.setSessionSecret(secret);
        return props;
    }

    /** 用固定密钥构造 TokenService。 */
    public static TokenService tokenService(HarnessProperties props) {
        return new TokenService(props, new SessionSecretResolver(props));
    }

    /** 用 {@link #TEST_SECRET} 构造 TokenService。 */
    public static TokenService tokenService() {
        return tokenService(props(TEST_SECRET));
    }
}
