package com.cosine.stock.app.notify.gateway;

import com.cosine.stock.domain.notify.ChannelType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * 邮件网关 MVP（票17 AC3 的"可替换 Gateway"实现）：以日志落地"发送"动作并返回 ok，
 * 便于本地/CI 无真实 SMTP 验证全链路；接口 {@link NotifyGateway} 即替换点 ——
 * 后续引入 spring-boot-starter-mail 时以 JavaMailSender 实现整体替换本类
 * （单测已用记录型假实现验证网关接缝，替换不影响调用方）。
 */
@Component
public class EmailNotifyGateway implements NotifyGateway {

    private static final Logger log = LoggerFactory.getLogger(EmailNotifyGateway.class);

    @Override
    public Set<ChannelType> supports() {
        return Set.of(ChannelType.EMAIL);
    }

    @Override
    public SendResult send(Delivery delivery) {
        // MVP：无真实 SMTP —— 收件人/标题入日志即视为送达（smtp 密码绝不入日志）
        log.info("[email-mvp] to={} subject={} bytes={}", delivery.config().get("to"),
                delivery.title(), delivery.message() == null ? 0 : delivery.message().length());
        return new SendResult(true, null, 0);
    }
}
