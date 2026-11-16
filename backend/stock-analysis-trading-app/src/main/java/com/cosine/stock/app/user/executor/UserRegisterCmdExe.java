package com.cosine.stock.app.user.executor;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.dto.RegisterCmd;
import com.cosine.stock.client.dto.UserVO;
import com.cosine.stock.client.exception.AuthErrors;
import com.cosine.stock.infrastructure.config.AuthProperties;
import com.cosine.stock.infrastructure.storage.audit.AuditLog;
import com.cosine.stock.infrastructure.storage.audit.AuditLogRepository;
import com.cosine.stock.infrastructure.storage.user.UserEntity;
import com.cosine.stock.infrastructure.storage.user.UserRepository;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.util.regex.Pattern;

/**
 * 用户注册（§9.2）：注册策略校验 → 唯一性校验 → 首用户 ADMIN → BCrypt 落库 → 审计。
 */
@Component
public class UserRegisterCmdExe {

    private static final Pattern USERNAME_PATTERN = Pattern.compile("^[a-zA-Z0-9_]{3,32}$");
    private static final int PASSWORD_MIN_LENGTH = 8;

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final AuthProperties authProperties;
    private final AuditLogRepository auditLogRepository;

    public UserRegisterCmdExe(UserRepository userRepository, PasswordEncoder passwordEncoder,
                              AuthProperties authProperties, AuditLogRepository auditLogRepository) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.authProperties = authProperties;
        this.auditLogRepository = auditLogRepository;
    }

    public UserVO execute(RegisterCmd cmd) {
        checkStrategy(cmd);
        validate(cmd);

        if (userRepository.findByUsername(cmd.username()).isPresent()) {
            throw AuthErrors.usernameTaken(cmd.username());
        }

        // 首个注册用户自动 ADMIN（§9.2）
        // 首用户判定排除 SYSTEM 哨兵（id=0，V39 物化）——否则首个真实注册永远拿不到 ADMIN
        String role = userRepository.countByIdGreaterThan(0L) == 0 ? "ADMIN" : "USER";
        UserEntity saved = userRepository.save(new UserEntity(
                cmd.username(), passwordEncoder.encode(cmd.password()), cmd.nickname(), role));

        auditLogRepository.save(new AuditLog(saved.getId(), "USER_REGISTER",
                "{\"role\":\"" + role + "\"}"));
        return new UserVO(saved.getId(), saved.getUsername(), saved.getNickname(), saved.getRole());
    }

    private void checkStrategy(RegisterCmd cmd) {
        switch (authProperties.registrationStrategy()) {
            case CLOSED -> throw AuthErrors.registrationClosed();
            case INVITE -> {
                if (!authProperties.inviteCode().equals(cmd.inviteCode())) {
                    throw AuthErrors.inviteCodeInvalid();
                }
            }
            case OPEN -> { /* 放行 */ }
        }
    }

    private static void validate(RegisterCmd cmd) {
        if (cmd.username() == null || !USERNAME_PATTERN.matcher(cmd.username()).matches()) {
            throw new BizException("AUTH-006", "用户名须为 3-32 位字母数字下划线");
        }
        if (cmd.password() == null || cmd.password().length() < PASSWORD_MIN_LENGTH) {
            throw new BizException("AUTH-007", "密码长度至少 " + PASSWORD_MIN_LENGTH + " 位");
        }
    }
}
