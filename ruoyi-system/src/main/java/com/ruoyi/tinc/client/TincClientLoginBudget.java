package com.ruoyi.tinc.client;

/** 登录流程只消费尝试额度。请求来源识别、Redis 键和计数窗口由适配器负责。 */
public interface TincClientLoginBudget {
    /** 返回等待秒数，零表示允许继续认证。 */
    long consume(String target);

    void clearCredential(String target);

    final class LimiterUnavailableException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        public LimiterUnavailableException(Throwable cause) {
            super("Client login limiter unavailable", cause);
        }
    }
}
