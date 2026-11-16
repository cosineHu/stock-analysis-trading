-- V38: 用户域表补 users 外键（ON DELETE CASCADE）+ 存量孤儿清理
--
-- 背景（2026-11-16 扫场发现，checkpoint 补记·三十二）：全库此前无任何指向
-- users 的外键，行级归属完全靠应用层 `WHERE user_id = ?` 过滤兜底——应用内
-- 无删号端点时相安无事，但运维直删用户即留下跨表孤儿（实测 6 表 42 行：
-- screener_runs/watchlists/audit_logs/user_config_values/track_registrations/
-- strategy_pool_state）。
--
-- 语义分界：
--   * 用户**数据**表（24 张）→ 补 FK + ON DELETE CASCADE：删号即数据随之；
--   * audit_logs / ai_usage_logs **刻意不加**：审计与用量留痕独立于用户
--     存续（合规留痕语义），孤儿行按保留处理；
--   * 迁移内先清存量孤儿再加约束（Postgres 加 FK 要求存量行满足引用）。
--
-- 应用层不受影响：ownership 过滤照旧；FlowTest 走全新库无孤儿可清。

DELETE FROM screener_runs       WHERE user_id NOT IN (SELECT id FROM users);
DELETE FROM watchlists          WHERE user_id NOT IN (SELECT id FROM users);
DELETE FROM watchlist_groups    WHERE user_id NOT IN (SELECT id FROM users);
DELETE FROM watchlist_items     WHERE user_id NOT IN (SELECT id FROM users);
DELETE FROM monitor_rules       WHERE user_id NOT IN (SELECT id FROM users);
DELETE FROM user_config_values  WHERE user_id NOT IN (SELECT id FROM users);
DELETE FROM user_secrets        WHERE user_id NOT IN (SELECT id FROM users);
DELETE FROM user_llm_configs    WHERE user_id NOT IN (SELECT id FROM users);
DELETE FROM notification_channels WHERE user_id NOT IN (SELECT id FROM users);
DELETE FROM notification_routes WHERE user_id NOT IN (SELECT id FROM users);
DELETE FROM user_data_sources   WHERE user_id NOT IN (SELECT id FROM users);
DELETE FROM user_dataset_routing WHERE user_id NOT IN (SELECT id FROM users);
DELETE FROM alerts              WHERE user_id NOT IN (SELECT id FROM users);
DELETE FROM lots                WHERE user_id NOT IN (SELECT id FROM users);
DELETE FROM track_registrations WHERE user_id NOT IN (SELECT id FROM users);
DELETE FROM mining_runs         WHERE user_id NOT IN (SELECT id FROM users);
DELETE FROM research_candidates WHERE user_id NOT IN (SELECT id FROM users);
DELETE FROM agent_sessions      WHERE user_id NOT IN (SELECT id FROM users);
DELETE FROM push_subscriptions  WHERE user_id NOT IN (SELECT id FROM users);
DELETE FROM auth_tokens         WHERE user_id NOT IN (SELECT id FROM users);
DELETE FROM device_tokens       WHERE user_id NOT IN (SELECT id FROM users);
DELETE FROM custom_factors      WHERE user_id NOT IN (SELECT id FROM users);
DELETE FROM strategy_pool_state WHERE user_id NOT IN (SELECT id FROM users);
DELETE FROM guardian_runs       WHERE user_id NOT IN (SELECT id FROM users);

ALTER TABLE screener_runs         ADD CONSTRAINT fk_screener_runs_users FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE;
ALTER TABLE watchlists            ADD CONSTRAINT fk_watchlists_users FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE;
ALTER TABLE watchlist_groups      ADD CONSTRAINT fk_watchlist_groups_users FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE;
ALTER TABLE watchlist_items       ADD CONSTRAINT fk_watchlist_items_users FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE;
ALTER TABLE monitor_rules         ADD CONSTRAINT fk_monitor_rules_users FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE;
ALTER TABLE user_config_values    ADD CONSTRAINT fk_user_config_values_users FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE;
ALTER TABLE user_secrets          ADD CONSTRAINT fk_user_secrets_users FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE;
ALTER TABLE user_llm_configs      ADD CONSTRAINT fk_user_llm_configs_users FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE;
ALTER TABLE notification_channels ADD CONSTRAINT fk_notification_channels_users FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE;
ALTER TABLE notification_routes   ADD CONSTRAINT fk_notification_routes_users FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE;
ALTER TABLE user_data_sources     ADD CONSTRAINT fk_user_data_sources_users FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE;
ALTER TABLE user_dataset_routing  ADD CONSTRAINT fk_user_dataset_routing_users FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE;
ALTER TABLE alerts                ADD CONSTRAINT fk_alerts_users FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE;
ALTER TABLE lots                  ADD CONSTRAINT fk_lots_users FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE;
ALTER TABLE track_registrations   ADD CONSTRAINT fk_track_registrations_users FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE;
ALTER TABLE mining_runs           ADD CONSTRAINT fk_mining_runs_users FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE;
ALTER TABLE research_candidates   ADD CONSTRAINT fk_research_candidates_users FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE;
ALTER TABLE agent_sessions        ADD CONSTRAINT fk_agent_sessions_users FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE;
ALTER TABLE push_subscriptions    ADD CONSTRAINT fk_push_subscriptions_users FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE;
ALTER TABLE auth_tokens           ADD CONSTRAINT fk_auth_tokens_users FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE;
ALTER TABLE device_tokens         ADD CONSTRAINT fk_device_tokens_users FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE;
ALTER TABLE custom_factors        ADD CONSTRAINT fk_custom_factors_users FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE;
ALTER TABLE strategy_pool_state   ADD CONSTRAINT fk_strategy_pool_state_users FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE;
ALTER TABLE guardian_runs         ADD CONSTRAINT fk_guardian_runs_users FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE;
