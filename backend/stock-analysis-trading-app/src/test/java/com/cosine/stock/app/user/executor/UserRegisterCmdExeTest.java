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
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 用户体系 v2：注册策略分支（OPEN/INVITE/CLOSED）——此前唯一覆盖注册全链的
 * AuthFlowTest 只跑默认 OPEN；策略门与校验门在此纯单测钉死。
 * UserRepository/AuditLogRepository 为 CrudRepository 接口，动态代理做最小假体。
 */
class UserRegisterCmdExeTest {

    private static UserRepository users(Optional<UserEntity> found, AtomicInteger saves) {
        return users(found, saves, true);
    }

    private static UserRepository users(Optional<UserEntity> found, AtomicInteger saves,
                                        boolean sentinelPresent) {
        return (UserRepository) Proxy.newProxyInstance(
                UserRepository.class.getClassLoader(), new Class<?>[]{UserRepository.class},
                (proxy, method, args) -> {
                    if (method.isDefault()) {
                        // 接口 default 方法走默认实现（未来演进免疫）
                        return InvocationHandler.invokeDefault(proxy, method, args);
                    }
                    return switch (method.getName()) {
                    case "findByUsername" -> found;
                    case "lockSystemUserForRegistration" -> sentinelPresent ? Optional.of(0L) : Optional.empty();
                    // V39 SYSTEM 哨兵（id=0）后：首用户判定走 countByIdGreaterThan(0)
                    case "countByIdGreaterThan" -> found.isPresent() ? 1L : 0L;
                    case "save" -> {
                        saves.incrementAndGet();
                        yield args[0];
                    }
                    default -> null;
                    };
                });
    }

    private static AuditLogRepository audit(AtomicInteger writes) {
        return (AuditLogRepository) Proxy.newProxyInstance(
                AuditLogRepository.class.getClassLoader(), new Class<?>[]{AuditLogRepository.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("save")) {
                        writes.incrementAndGet();
                        return args[0];
                    }
                    return null;
                });
    }

    private static UserRegisterCmdExe exe(AuthProperties props, UserRepository repo, AuditLogRepository audit) {
        return new UserRegisterCmdExe(repo, new BCryptPasswordEncoder(), props, audit);
    }

    @Test
    void closedStrategyRejectsWithAuth001() {
        var exe = exe(new AuthProperties(AuthProperties.RegistrationStrategy.CLOSED, "", 5, 15),
                users(Optional.empty(), new AtomicInteger()), audit(new AtomicInteger()));
        assertThatThrownBy(() -> exe.execute(new RegisterCmd("someone", "password123", "", "")))
                .isInstanceOfSatisfying(BizException.class,
                        e -> assertThat(errCode(e)).isEqualTo(AuthErrors.REGISTRATION_CLOSED));
    }

    @Test
    void inviteStrategyRejectsWrongCodeAndAcceptsRightCode() {
        var exe = exe(new AuthProperties(AuthProperties.RegistrationStrategy.INVITE, "SECRETCODE", 5, 15),
                users(Optional.empty(), new AtomicInteger()), audit(new AtomicInteger()));
        assertThatThrownBy(() -> exe.execute(new RegisterCmd("someone", "password123", "", "WRONG")))
                .isInstanceOfSatisfying(BizException.class,
                        e -> assertThat(errCode(e)).isEqualTo(AuthErrors.INVITE_CODE_INVALID));
        UserVO vo = exe.execute(new RegisterCmd("someone", "password123", "", "SECRETCODE"));
        assertThat(vo.role()).isEqualTo("ADMIN");   // 空库首用户
    }

    @Test
    void firstUserSetupRegistersAdminAndRejectsConfiguredDatabase() {
        var open = new AuthProperties(AuthProperties.RegistrationStrategy.OPEN, "", 5, 15);
        var first = exe(open, users(Optional.empty(), new AtomicInteger()), audit(new AtomicInteger()));
        assertThat(first.executeFirstUserSetup(new RegisterCmd("bootstrap", "password123", "", "")).role())
                .isEqualTo("ADMIN");

        var configured = exe(open,
                users(Optional.of(new UserEntity("existing", "hash", "", "ADMIN")), new AtomicInteger()),
                audit(new AtomicInteger()));
        assertThatThrownBy(() -> configured.executeFirstUserSetup(
                new RegisterCmd("bootstrap", "password123", "", "")))
                .isInstanceOfSatisfying(BizException.class,
                        e -> assertThat(errCode(e)).isEqualTo("AUTH-TSP-002"));
    }

    @Test
    void missingSystemSentinelFailsClosedForRegisterAndFirstUserSetup() {
        var saves = new AtomicInteger();
        var audits = new AtomicInteger();
        var repo = users(Optional.empty(), saves, false);
        var exe = exe(new AuthProperties(AuthProperties.RegistrationStrategy.OPEN, "", 5, 15),
                repo, audit(audits));
        var command = new RegisterCmd("someone", "password123", "", "");

        assertThatThrownBy(() -> exe.execute(command))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SYSTEM user sentinel");
        assertThatThrownBy(() -> exe.executeFirstUserSetup(command))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SYSTEM user sentinel");
        assertThat(saves).hasValue(0);
        assertThat(audits).hasValue(0);
    }

    @Test
    void openStrategyRegistersUserAndAudits() {
        var saves = new AtomicInteger();
        var audits = new AtomicInteger();
        var exe = exe(new AuthProperties(AuthProperties.RegistrationStrategy.OPEN, "", 5, 15),
                users(Optional.empty(), saves), audit(audits));
        UserVO vo = exe.execute(new RegisterCmd("someone_1", "password123", "昵称", ""));
        assertThat(vo.username()).isEqualTo("someone_1");
        assertThat(saves.get()).isEqualTo(1);
        assertThat(audits.get()).isEqualTo(1);
    }

    @Test
    void duplicateUsernameRejected() {
        var existing = Optional.of(new UserEntity("taken", "hash", "", "USER"));
        var exe = exe(new AuthProperties(AuthProperties.RegistrationStrategy.OPEN, "", 5, 15),
                users(existing, new AtomicInteger()), audit(new AtomicInteger()));
        assertThatThrownBy(() -> exe.execute(new RegisterCmd("taken", "password123", "", "")))
                .isInstanceOfSatisfying(BizException.class,
                        e -> assertThat(errCode(e)).isEqualTo(AuthErrors.USERNAME_TAKEN));
    }

    private static String errCode(BizException e) {
        return e.getErrCode();
    }
}
