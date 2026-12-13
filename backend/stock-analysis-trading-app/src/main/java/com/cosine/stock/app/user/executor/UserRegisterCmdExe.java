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
import org.springframework.transaction.annotation.Transactional;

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

    @Transactional
    public UserVO execute(RegisterCmd cmd) {
        checkStrategy(cmd);
        validate(cmd);

        // 所有首用户竞争者锁同一条 V39 SYSTEM 哨兵行；锁在当前事务提交前持续持有。
        // 先锁再查用户名/计数，避免并行注册同时观察空库并各自分配 ADMIN。
        userRepository.lockSystemUserForRegistration()
                .orElseThrow(() -> new IllegalStateException("SYSTEM user sentinel (id=0) is missing"));

        return registerLocked(cmd);
    }

    /** TSP 首次 setup 专用入口：空库判定和首用户注册共享同一把数据库行锁。 */
    @Transactional
    public UserVO executeFirstUserSetup(RegisterCmd cmd) {
        userRepository.lockSystemUserForRegistration()
                .orElseThrow(() -> new IllegalStateException("SYSTEM user sentinel (id=0) is missing"));
        if (userRepository.countByIdGreaterThan(0L) > 0) {
            throw new BizException("AUTH-TSP-002", "访问密码已设置，请直接登录");
        }
        checkStrategy(cmd);
        validate(cmd);
        return registerLocked(cmd);
    }

    /** Caller must hold the SYSTEM sentinel lock in the transaction. */
    private UserVO registerLocked(RegisterCmd cmd) {
        if (userRepository.findByUsername(cmd.username()).isPresent()) {
            throw AuthErrors.usernameTaken(cmd.username());
        }

        // 首个注册用户自动 ADMIN（§9.2）；SYSTEM 哨兵 id=0 不属于真实用户。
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
