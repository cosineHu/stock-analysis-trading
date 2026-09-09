-- V22: 票 M4.5-05④ 挖掘候选升格（promote）溯源列。research_candidates 既有
-- 表（V18，票 M4-07 CRUD 面）不重建，纯增量三步：
--
--   1. provenance 两列（TSP CandidateStore.create_or_get_by_provenance 的幂等
--      键，app/backtest/candidates.py 同名语义）：
--     * origin_run_id         VARCHAR(32)  NULL——升格来源 mining run（V20
--       mining_runs.run_id 同形态 32 位 hex；手工/非挖掘来源候选为 NULL）；
--     * candidate_signature   VARCHAR(64)  NULL——run 产物内候选签名（TSP
--       compute_candidate_signature：factor:<names>|w:<%g>|d:<±1> /
--       strategy:<id>，最长约 128 内；64 宽冗余）。
--   2. status CHECK 替换：'promoted' 入列（promote 动作 = 直接以 promoted
--      落库，区别于 pending→validated 人工评审链；DROP 再 ADD——PostgreSQL
--      ADD CONSTRAINT 无 IF NOT EXISTS 且 CHECK 不可 ALTER MODIFY，先删后建
--      值集 pending/validated/rejected/promoted fail-closed）。
--   3. 部分唯一索引（幂等裁决面）：同 user + origin_run_id +
--      candidate_signature 至多一行——重复 promote 直接返回既有行
--      （MiningCandidatePromotionExe.findByProvenance 查重 + 并发双击由
--      DuplicateKeyException 收敛，TSP create_or_get_by_provenance 同语义）。
--      WHERE origin_run_id IS NOT NULL：手工候选（无溯源）不受唯一性约束。
--
--   查重/回写 SQL 在 app 层 JdbcTemplate（ResearchCandidateRepository 无
--   provenance 面且 CRUD 校验白名单不含 promoted，票05 裁量：promote 走
--   MiningCandidatePromotionExe 直插，候选列表/详情读面复用既有仓库）。
ALTER TABLE research_candidates
    ADD COLUMN origin_run_id       VARCHAR(32) NULL,
    ADD COLUMN candidate_signature VARCHAR(64) NULL;

ALTER TABLE research_candidates DROP CONSTRAINT ck_research_candidates_status;

ALTER TABLE research_candidates
    ADD CONSTRAINT ck_research_candidates_status
    CHECK (status IN ('pending', 'validated', 'rejected', 'promoted'));

CREATE UNIQUE INDEX uq_research_candidates_provenance
    ON research_candidates (user_id, origin_run_id, candidate_signature)
    WHERE origin_run_id IS NOT NULL;
