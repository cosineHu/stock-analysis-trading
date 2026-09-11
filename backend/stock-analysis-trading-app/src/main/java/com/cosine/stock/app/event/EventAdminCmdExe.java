package com.cosine.stock.app.event;

import com.cosine.stock.client.exception.EventErrors;
import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.infrastructure.storage.user.UserRepository;
import com.cosine.stock.infrastructure.storage.event.EventRepository;
import com.cosine.stock.infrastructure.storage.user.UserEntity;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.UUID;

/**
 * 事件手工录入（票 M8-01，spec Q2 供给路径②）：ADMIN 用户经
 * {@code POST /api/events} 录入 FOMC/政策等外部日程——本仓不预填任何未核验
 * 日期（零编造），外部日程以官方公布为准由用户录入。参数校验 fail-closed。
 */
@Component
public class EventAdminCmdExe {

    private final EventRepository events;
    private final UserContextResolver users;
    private final UserRepository userRepository;

    public EventAdminCmdExe(EventRepository events, UserContextResolver users,
                            UserRepository userRepository) {
        this.events = events;
        this.users = users;
        this.userRepository = userRepository;
    }

    /** 录入产物：稳定 id（manual- 前缀 + 随机段）。 */
    public record Created(String id) {
    }

    public Created createManual(String title, LocalDate date, String scope, String note) {
        if (title == null || title.isBlank() || title.length() > 200) {
            throw EventErrors.schemaInvalid("title 必须为 1-200 字符");
        }
        if (date == null) {
            throw EventErrors.schemaInvalid("date 不能为空（yyyy-MM-dd）");
        }
        long userId = users.currentUserId();
        requireAdmin(userId);
        String id = "manual-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        events.insertManual(id, title.strip(), date, date,
                scope == null || scope.isBlank() ? null : scope.strip(),
                note == null || note.isBlank() ? null : note.strip(), userId);
        return new Created(id);
    }

    /** ADMIN 判定（LiveInputPackSource firstAdminId 同源：role=ADMIN status=ACTIVE）。 */
    private void requireAdmin(long userId) {
        boolean admin = userRepository.findByRoleAndStatusOrderByIdAsc("ADMIN", "ACTIVE").stream()
                .map(UserEntity::getId)
                .anyMatch(id -> id != null && id == userId);
        if (!admin) {
            throw EventErrors.forbidden();
        }
    }

    /** 日期解析（控制器入参 String→LocalDate；非法 → null 由调用方校验）。 */
    public static LocalDate parseDate(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
