-- V39: 物化 SYSTEM 全局层用户（id=0）
--
-- 背景（checkpoint 补记·三十三）：user_config_values 以 user_id=0 为 SYSTEM
-- 全局层哨兵（UserConfigValueRepository.SYSTEM_USER_ID）——该表自 V38 起对
-- users 有外键，哨兵必须有对应 users 行才可插入。
--
-- 序列从 1 起，id=0 永不与真实用户冲突；password_hash 取随机不可反推值，
-- 该账号不用于登录。role 取 'ADMIN'（被引用时权限语义为超集，无业务路径
-- 读取此行）。

INSERT INTO users (id, username, password_hash, nickname, role, status)
VALUES (0, 'system',
        '$2a$10$systemuserseednotusedforauthentication0000000000000000000000',
        'SYSTEM', 'ADMIN', 'ACTIVE')
ON CONFLICT (id) DO NOTHING;
