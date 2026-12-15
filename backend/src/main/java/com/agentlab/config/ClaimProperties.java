package com.agentlab.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 领取相关的可调参数。
 *
 * <p>只放「会随部署环境变化」的值。扫描周期刻意不在这里：它是协议行为的一部分
 * （长轮询在 5 秒粒度上再试），做成配置项会让同一份契约在不同部署下表现不同。
 */
@Component
@ConfigurationProperties(prefix = "agentlab.claim")
@Getter
@Setter
public class ClaimProperties {

    /** 每次领取授予的租约时长（秒），随任务信封的 {@code lease_seconds} 下发。 */
    private int leaseSeconds = 60;
}
