-- V34: 候选票 04 决策尺度+完整性护栏包（吸收 spec；DSA src/schemas/decision_scale.py
-- decision-scale-v1 + analyzer.py 资金流降级夹分语义移植）。
--   * scale            = score 所落五档带 key（strong_buy/buy/watch/reduce/sell）
--   * raw_score        = 护栏前原始评分（夹分审计）
--   * guardrail_reason = 已施加的护栏说明（矛盾/夹分/回填，多因『；』连接）
--   * stop_backfilled  = 止损占位回填标记（缺失时按基准收 -3% 保守档回填，显式标注）
ALTER TABLE decision_signals ADD COLUMN scale VARCHAR(16);
ALTER TABLE decision_signals ADD COLUMN raw_score INT;
ALTER TABLE decision_signals ADD COLUMN guardrail_reason TEXT;
ALTER TABLE decision_signals ADD COLUMN stop_backfilled BOOLEAN NOT NULL DEFAULT FALSE;
