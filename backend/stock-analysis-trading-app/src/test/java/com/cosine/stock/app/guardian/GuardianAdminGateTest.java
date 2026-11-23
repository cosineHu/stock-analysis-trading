package com.cosine.stock.app.guardian;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.client.exception.GuardianErrors;
import com.cosine.stock.infrastructure.storage.user.UserEntity;
import com.cosine.stock.infrastructure.storage.user.UserRepository;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * M107 归属校验闸门（{@link GuardianAdminGate}）单测锚：
 *
 * <ul>
 *   <li>ADMIN 成员放行；USER 成员 → 403 GUARDIAN-403（码与状态两端都锁——
 *       码错会让前端文案失配，状态错会退化成 400 缺省面）；</li>
 *   <li><b>V39 SYSTEM 哨兵（id=0，role=ADMIN）算 ADMIN 成员</b>——与
 *       {@code firstRealActiveAdmin()} 的「借用身份排除哨兵」刻意不同向，
 *       两个语义混用就是 M107 之前那种「抄一份判定、某一处漏过滤」的温床；</li>
 *   <li>非 ACTIVE 的 ADMIN 不算（status 过滤在位）。</li>
 * </ul>
 */
class GuardianAdminGateTest {

    /** UserContextResolver 是具体类——覆写 currentUserId 即可免 SecurityContext。 */
    static final class UsersStub extends UserContextResolver {
        long userId;

        UsersStub(long userId) {
            super(null);
            this.userId = userId;
        }

        @Override
        public long currentUserId() {
            return userId;
        }
    }

    /** 只有这些 id 是 ACTIVE ADMIN（其余查询按空集答）。 */
    static UserRepository repoWith(Set<Long> adminIds) {
        List<UserEntity> admins = adminIds.stream().map(GuardianAdminGateTest::user).toList();
        return (UserRepository) Proxy.newProxyInstance(
                UserRepository.class.getClassLoader(),
                new Class<?>[]{UserRepository.class},
                (proxy, method, args) -> {
                    if (method.isDefault()) {
                        return InvocationHandler.invokeDefault(proxy, method, args);
                    }
                    if ("findByRoleAndStatusOrderByIdAsc".equals(method.getName())) {
                        // 只应答 ACTIVE 查询：判定的 status 过滤靠传参，桩如实回映
                        return "ACTIVE".equals(args[1]) ? admins : List.of();
                    }
                    Class<?> rt = method.getReturnType();
                    if (rt == Optional.class) {
                        return Optional.empty();
                    }
                    if (List.class.isAssignableFrom(rt)) {
                        return List.of();
                    }
                    if (rt == boolean.class) {
                        return false;
                    }
                    if (rt == long.class || rt == int.class) {
                        return 0;
                    }
                    return null;
                });
    }

    /** 9 参全量构造器 package-private → 公共 4 参 + 反射补 id。 */
    static UserEntity user(long id) {
        UserEntity user = new UserEntity("u" + id, "x", "u" + id, "ADMIN");
        try {
            Field field = user.getClass().getDeclaredField("id");
            field.setAccessible(true);
            field.set(user, id);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        return user;
    }

    @Test
    void adminMemberPassesAndUserIsRejectedWithNamedCode() {
        GuardianAdminGate gate = new GuardianAdminGate(
                new UsersStub(7L), repoWith(Set.of(7L)));
        gate.requireAdmin();   // ADMIN 成员 → 不抛

        GuardianAdminGate userGate = new GuardianAdminGate(
                new UsersStub(8L), repoWith(Set.of(7L)));
        assertThatThrownBy(userGate::requireAdmin)
                .isInstanceOf(BizException.class)
                .hasMessageContaining("仅 ADMIN")
                .satisfies(e -> assertThat(((BizException) e).getErrCode())
                        .isEqualTo(GuardianErrors.FORBIDDEN));
    }

    @Test
    void sentinelIdZeroCountsAsAdminMemberButBorrowedIdentitySkipsIt() {
        // 成员判定：哨兵是 ADMIN（V39 设计语义）
        guardianGateFor(0L, Set.of(7L, 0L)).requireAdmin();
        // 借用身份：哨兵被排除 → 7 才是借用者（两语义不可混用）
        assertThat(repoWith(Set.of(7L, 0L)).firstRealActiveAdmin()
                .map(UserEntity::getId)).contains(7L);
    }

    @Test
    void adminWithoutActiveStatusIsNotAMember() {
        // 桩对非 ACTIVE 查询回空集——映射到真实库即「status=DISABLED 的 ADMIN」。
        // 用倒推法锁住 status 参数确实传了 ACTIVE：把桩改成只认 SUSPENDED，
        // 若实现漏传 ACTIVE 就会反向通过。
        UserRepository onlySuspended = (UserRepository) Proxy.newProxyInstance(
                UserRepository.class.getClassLoader(),
                new Class<?>[]{UserRepository.class},
                (proxy, method, args) -> {
                    if (method.isDefault()) {
                        return InvocationHandler.invokeDefault(proxy, method, args);
                    }
                    if ("findByRoleAndStatusOrderByIdAsc".equals(method.getName())) {
                        return "SUSPENDED".equals(args[1]) ? List.of(user(7L)) : List.of();
                    }
                    Class<?> rt = method.getReturnType();
                    if (rt == Optional.class) {
                        return Optional.empty();
                    }
                    if (List.class.isAssignableFrom(rt)) {
                        return List.of();
                    }
                    if (rt == boolean.class) {
                        return false;
                    }
                    if (rt == long.class || rt == int.class) {
                        return 0;
                    }
                    return null;
                });
        assertThatThrownBy(new GuardianAdminGate(new UsersStub(7L), onlySuspended)::requireAdmin)
                .isInstanceOf(BizException.class);
        assertThat(onlySuspended.isAdminMember(7L)).isFalse();
    }

    private static GuardianAdminGate guardianGateFor(long userId, Set<Long> adminIds) {
        return new GuardianAdminGate(new UsersStub(userId), repoWith(adminIds));
    }
}