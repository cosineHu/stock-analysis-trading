-- M155（上游 839152899 auction-strategy-window 同名契约）：竞价评估窗系统级
-- 偏好（SYSTEM 层单份，配置中心 registry 缺省 + 覆盖行，改即生效）。
-- 语义映射：上游窗口驱动「竞价策略评估」（窗口内只评 strategy 规则）；本仓
-- strategy 规则吃竞价定型盘需当日合成 enriched 面（结构性未建，补记二百三十五
-- 登记）→ 三键驱动<b>竞价落定轮</b>（price/ladder × 竞价数据，LadderOfficialExe.
-- auctionWindowActive）的启停与起止。
-- 缺省窗沿用本仓部署缺省 09:15:00–09:30:00（未采上游 09:25:30——静默收窄既有
-- 竞价轮属行为回归；app.screener.ladder.auction-window-* 仍为部署级兜底来源）。
INSERT INTO config_definitions (config_key, category, value_type, default_value, scope, validation_rule, description, sort)
VALUES
  ('auction.window_enabled', 'market', 'BOOL', 'true', 'SYSTEM', NULL,
   '竞价评估窗总开关（关闭 = 竞价落定轮不评估，主轮连续竞价语义不变）', 30),
  ('auction.window_start', 'market', 'STRING', '09:15:00', 'SYSTEM', NULL,
   '竞价评估窗开始时刻（HH:MM:SS；数据源定型时刻变化时在此调整）', 31),
  ('auction.window_end', 'market', 'STRING', '09:30:00', 'SYSTEM', NULL,
   '竞价评估窗结束时刻（HH:MM:SS；窗口外连续竞价规则照常主轮评估）', 32);
