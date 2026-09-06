package com.cosine.stock.app.user.executor;

import com.cosine.stock.client.dto.LoginCmd;
import com.cosine.stock.client.dto.UserVO;
import com.cosine.stock.client.exception.AuthErrors;
import com.cosine.stock.infrastructure.config.AuthProperties;
import com.cosine.stock.infrastructure.storage.audit.AuditLog;
import com.cosine.stock.infrastructure.storage.audit.AuditLogRepository;
import com.cosine.stock.infrastructure.storage.user.UserEntity;
import com.cosine.stock.infrastructure.storage.user.UserRepository;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * 登录校验（§9.2）：锁定检查 → BCrypt 比对 → 失败计数/锁定 → 审计。
 * 认证通过后由 adapter 写入 SecurityContext（Redis 会话）。
 */
@Component
public class LoginQryExe {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final AuthProperties authProperties;
    private final AuditLogRepository auditLogRepository;
    private final Clock clock;

    public LoginQryExe(UserRepository userRepository, PasswordEncoder passwordEncoder,
                       AuthProperties authProperties, AuditLogRepository auditLogRepository, Clock clock) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.authProperties = authProperties;
        this.auditLogRepository = auditLogRepository;
        this.clock = clock;
    }

    public UserVO execute(LoginCmd cmd, String sourceIp) {
        UserEntity user = userRepository.findByUsername(cmd.username())
                .orElseThrow(AuthErrors::credentialsInvalid);   // 不区分「用户不存在/密码错」

        Instant now = Instant.now(clock);
        if (user.isLocked(now)) {
            audit(user.getId(), "locked", sourceIp, null);
            throw AuthErrors.accountLocked();
        }

        if (!passwordEncoder.matches(cmd.password(), user.getPasswordHash())) {
            user.onLoginFailure(authProperties.maxFailedAttempts(),
                    now.plus(Duration.ofMinutes(authProperties.lockMinutes())));
            userRepository.save(user);
            audit(user.getId(), "failure", sourceIp, user.getFailedAttempts());
            throw AuthErrors.credentialsInvalid();
        }

        user.onLoginSuccess();
        userRepository.save(user);
        audit(user.getId(), "success", sourceIp, null);
        return new UserVO(user.getId(), user.getUsername(), user.getNickname(), user.getRole());
    }

    /**
     * 审计明细 JSON。sourceIp 来自 X-Forwarded-For（外部可控），
     * 白名单过滤防 JSON 注入，保证落库的 detail 恒为合法 JSON。
     */
    private void audit(Long userId, String result, String sourceIp, Integer failedAttempts) {
        String ip = sourceIp == null ? "" : sourceIp.replaceAll("[^A-Za-z0-9.:,/ ]", "");
        String extra = failedAttempts == null ? "" : ",\"failedAttempts\":" + failedAttempts;
        auditLogRepository.save(new AuditLog(userId, "USER_LOGIN",
                "{\"result\":\"" + result + "\",\"ip\":\"" + ip + "\"" + extra + "}"));
    }
}
