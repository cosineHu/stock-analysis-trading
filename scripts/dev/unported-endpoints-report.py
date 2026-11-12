"""未移植端点登记表生成器：把「vendor 前端有调用、Java 后端无端点」的面按
「页面是否真的会用」分级，输出 markdown 登记表。

为什么要分级：`check-endpoint-coverage.py` 只回答「缺不缺」，但缺口的**严重度**
取决于这个调用是不是死代码——

- **LIVE**：有页面/组件实际调用。用户点得到，点了就 404
  （策略池 v2 那类「从可用变不可用」）。
- **DORMANT**：只在 `lib/api.ts` 声明、没有调用方。当前不影响用户，但一旦有页面
  接入即变成 LIVE（埋着的雷）。

抽取逻辑在 `api_surface.py`（与另两个脚本共用），那里记录了五条历史漏判及成因。
输出直接覆盖 docs/upstream/unported-endpoints.md（生成物，勿手改）。
"""
import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import api_surface as surface  # noqa: E402

ROOT = pathlib.Path(__file__).resolve().parents[2]
FE_ROOT = ROOT / 'external/tick-stock-panel/frontend/src'
JAVA_ROOT = ROOT / 'backend'
OUT = ROOT / 'docs/upstream/unported-endpoints.md'
API_TS = 'lib/api.ts'

calls = surface.frontend_calls(FE_ROOT)          # 端点 → {方法 → 引用文件}
missing = surface.missing_endpoints(FE_ROOT, JAVA_ROOT)

# ── 调用方判定 ───────────────────────────────────────────────────────────
#
# 不能只看 `api.<name>` 包装：custom/assistant/client.ts、
# custom/paper/executionClient.ts 等扩展模块自带 fetch（"不修改核心 api.ts"
# 是它们的既定纪律），只认 api.* 会把在用的端点误判成死代码。
#
# api.ts 自身不算调用方（那里只是声明）。
source_files = [p for p in list(FE_ROOT.rglob('*.ts')) + list(FE_ROOT.rglob('*.tsx'))
                if '.test.' not in p.name]

endpoint_to_names = surface.frontend_api_names((FE_ROOT / API_TS).read_text(encoding='utf-8'))

callers: dict[str, set[str]] = {}
for p in source_files:
    rel = str(p.relative_to(FE_ROOT))
    if rel.replace('\\', '/') == API_TS:
        continue
    text = p.read_text(encoding='utf-8', errors='ignore')
    for ep, names in endpoint_to_names.items():
        if any(f'api.{name}' in text for name in names):
            callers.setdefault(ep, set()).add(rel)
    for ep in surface.iter_api_paths(text):
        callers.setdefault(ep, set()).add(rel)

live = sorted(ep for ep in missing if callers.get(ep))
dormant = sorted(ep for ep in missing if not callers.get(ep))

FAMILIES = [
    ('paper', '模拟盘（Paper Trading）'),
    ('backtest/guardian', '策略守护（Guardian）'),
    ('backtest/lab', '回测实验室（Lab）'),
    ('backtest/mining/lock', '挖掘锁（Mining Lock）'),
    ('custom/assistant', '自定义助手（Assistant）'),
    ('custom/paper-execution', '模拟盘执行通道'),
    ('custom/source-packages', '数据源插件包'),
    ('data/integrity', '数据完整性巡检'),
    ('data/schema', '数据 schema'),
    ('data/workload', '数据负载'),
    ('ext-data', '扩展数据表（Ext Data）'),
    ('ext-pages', '扩展页面包（Ext Pages）'),
    ('upgrade-guard', '升级守卫（Upgrade Guard）'),
    ('rps/rotation', 'RPS 轮动'),
    ('sector-rotation', '板块轮动'),
    ('financials/analyze', '财报 AI 分析'),
    ('financials', '财报数据面'),
    ('stock-analysis/analyze', '个股 AI 分析'),
    ('stock-analysis', '个股分析'),
    ('intraday', '盘中流'),
    ('kline', 'K 线'),
    ('market-recap', '复盘'),
    ('pipeline/adj-factor', '复权因子管道'),
    ('settings/preferences', '设置项写开关'),
    ('settings', '设置中心未移植项'),
    ('strategies/ai', '策略 AI 迭代'),
    ('strategies/build', '策略构建流'),
    ('strategies/code', '策略代码'),
    ('strategies', '策略管理'),
    ('task-registry', '任务注册表'),
    ('watchlist', '自选导入'),
    ('regime', '市场环境（Regime）'),
]


def family_of(ep: str) -> str:
    for prefix, label in FAMILIES:
        if ep.startswith(prefix):
            return label
    return '其他'


def render() -> str:
    lines = [
        '# 未移植端点登记（vendor 有调用 · 后端无端点）',
        '',
        '> **生成物**：`python scripts/dev/unported-endpoints-report.py` 覆盖重写，勿手改。',
        '',
        '## 读法',
        '',
        '| 分级 | 含义 | 处置 |',
        '|---|---|---|',
        '| **LIVE** | 有页面/组件真的调用，用户点得到 | 点下去 404。真缺口，按族排期或补「如实拒绝」占位 |',
        '| **DORMANT** | 只在 `lib/api.ts` 登记、无调用方 | 当前不影响用户；一旦有页面接入即变 LIVE（埋着的雷） |',
        '',
        f'合计 **{len(missing)}** 条：LIVE {len(live)} / DORMANT {len(dormant)}。',
        '',
        '**「缺」的判定按 (方法, 路径) 二元组**。同一路径不同方法算不同端点——'
        '`GET /api/settings/preferences/{name}` 存在过，不代表 '
        '`PUT /api/settings/preferences/quote-interval` 存在；只比路径会把整族写开关'
        '判成「已实现」。',
        '',
        '**判定纪律**：本表只登记「前端会发请求而后端没挂」的面，不判「该不该有」。'
        '是否排期取决于该子系统是否在 `docs/INTEGRATION-PLAN.md` 路线图内——'
        '不在册的族属「上游能力本仓暂无对应子系统」，不是漏移植。',
        '',
        '## 按族汇总',
        '',
        '| 族 | LIVE | DORMANT | 合计 |',
        '|---|---|---|---|',
    ]
    groups: dict[str, dict[str, list[str]]] = {}
    for ep in missing:
        fam = family_of(ep)
        bucket = groups.setdefault(fam, {'live': [], 'dormant': []})
        bucket['live' if callers.get(ep) else 'dormant'].append(ep)
    for fam in sorted(groups, key=lambda f: (-len(groups[f]['live']), -len(groups[f]['dormant']), f)):
        g = groups[fam]
        lines.append(f'| {fam} | {len(g["live"])} | {len(g["dormant"])} | {len(g["live"]) + len(g["dormant"])} |')

    lines += ['', '## LIVE（有页面调用，点了就 404）', '']
    for fam in sorted(groups, key=lambda f: (-len(groups[f]['live']), f)):
        g = groups[fam]
        if not g['live']:
            continue
        lines += [f'### {fam}', '', '| 端点 | 方法 | 调用方 |', '|---|---|---|']
        for ep in g['live']:
            who = sorted(callers.get(ep, set()))
            shown = ', '.join(who[:3])
            more = '' if len(who) <= 3 else f' 等 {len(who)} 处'
            verbs = '/'.join(sorted(missing[ep]))
            lines.append(f'| `{ep}` | {verbs} | {shown}{more} |')
        lines.append('')

    lines += ['## DORMANT（仅 api.ts 声明）', '']
    for fam in sorted(groups, key=lambda f: (-len(groups[f]['dormant']), f)):
        g = groups[fam]
        if not g['dormant']:
            continue
        lines += [f'### {fam}', '']
        for ep in g['dormant']:
            lines.append(f"- `{ep}` — {'/'.join(sorted(missing[ep]))}")
        lines.append('')

    lines += [
        '## 复核命令',
        '',
        '```bash',
        'python scripts/dev/check-endpoint-coverage.py    # 全量对表（缺多少）',
        'python scripts/dev/check-pull-endpoint-delta.py  # 只看本次 pull 新增（pull 配套义务）',
        'python scripts/dev/unported-endpoints-report.py  # 重写本表（生死分级）',
        '```',
        '',
    ]
    return '\n'.join(lines)


OUT.parent.mkdir(parents=True, exist_ok=True)
OUT.write_text(render(), encoding='utf-8')
print(f'{OUT.relative_to(ROOT)}: {len(missing)} 未移植（LIVE {len(live)} / DORMANT {len(dormant)}）')

BASELINE_PATH = ROOT / 'docs/upstream/unported-live-baseline.json'

if '--write-baseline' in sys.argv:
    # 口径变更时（抽取规则修正、分级调整）显式重写基线，并打印差量供人工复核。
    # 不能让它随 --check 隐式发生：基线是「已接受的欠债」，改动必须留痕。
    import json
    old = set(json.loads(BASELINE_PATH.read_text(encoding='utf-8'))) if BASELINE_PATH.exists() else set()
    current = sorted(live)
    BASELINE_PATH.write_text(json.dumps(current, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    added = sorted(set(current) - old)
    removed = sorted(old - set(current))
    print(f'基线已重写：{BASELINE_PATH.relative_to(ROOT)}（{len(old)} → {len(current)}）')
    if added:
        print(f'  新增 {len(added)}：')
        for ep in added[:40]:
            print('   +', ep)
        if len(added) > 40:
            print(f'   … 另 {len(added) - 40} 条')
    if removed:
        print(f'  移除 {len(removed)}：')
        for ep in removed[:40]:
            print('   -', ep)
        if len(removed) > 40:
            print(f'   … 另 {len(removed) - 40} 条')
    sys.exit(0)

if '--check' in sys.argv:
    # CI 守线模式：LIVE 清单不得超出已登记基线（新出现 = 有页面接了未实现的端点）。
    # DORMANT 不设防——api.ts 声明属上游形状，接入前不影响用户。
    import json
    current = sorted(live)
    if not BASELINE_PATH.exists():
        print(f'缺少基线文件 {BASELINE_PATH.relative_to(ROOT)}，'
              f'先跑 python scripts/dev/unported-endpoints-report.py --write-baseline')
        sys.exit(1)
    baseline = set(json.loads(BASELINE_PATH.read_text(encoding='utf-8')))
    new = [ep for ep in current if ep not in baseline]
    fixed = sorted(baseline - set(current))
    if fixed:
        print(f'已被实现/移除（请从基线删除 {len(fixed)} 条）：')
        for ep in fixed:
            print('  -', ep)
    if new:
        print(f'\n新增 LIVE 未移植端点 {len(new)}（有页面调用但后端无端点）：')
        for ep in new:
            print('  +', ep, '←', ', '.join(sorted(callers.get(ep, set()))[:2]))
        sys.exit(1)
    print(f'LIVE 基线核对通过（{len(current)} 条，无新增）')
