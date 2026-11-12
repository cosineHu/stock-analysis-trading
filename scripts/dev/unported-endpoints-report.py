"""未移植端点登记表生成器：把「vendor 前端有调用、Java 后端无端点」的面按
「页面是否真的会用」分级，输出 markdown 登记表。

为什么要分级：`check-endpoint-coverage.py` 只回答「缺不缺」，但缺口的**严重度**
取决于这个调用是不是死代码——

- **LIVE**：有页面/组件实际 `api.<name>(...)` 调用。用户点得到，点了就 404
  （策略池 v2 那类「从可用变不可用」）。
- **DORMANT**：只在 `lib/api.ts` 声明、没有调用方。当前不影响用户，但一旦有页面
  接入即变成 LIVE，属「埋着的雷」。

判定口径与 `check-endpoint-coverage.py` 一致（剥 /api/、{} 归一、全限定注解）。
输出直接覆盖 docs/upstream/unported-endpoints.md（生成物，勿手改）。
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parents[2]
FE_ROOT = ROOT / 'external/tick-stock-panel/frontend/src'
JAVA_ROOT = ROOT / 'backend'
OUT = ROOT / 'docs/upstream/unported-endpoints.md'

fe_pat = re.compile(r"['\"`](/api/[A-Za-z0-9_/{}.:${}-]+)['\"`]")


def norm(url: str) -> str:
    url = url.split('?')[0]
    url = re.sub(r'\$\{[^}]*\}', '{}', url)
    url = re.sub(r'\{[^}]*\}', '{}', url)
    return url[len('/api/'):].strip('/')


# ── 前端：路径 → 声明它的 api 方法名（api.ts）＋ 实际调用方（页面/组件）──────────
api_ts = (FE_ROOT / 'lib/api.ts').read_text(encoding='utf-8')
method_start = re.compile(r'^\s{2}(\w+):')
path_in_api = re.compile(r"['\"`](/api/[A-Za-z0-9_/{}.:${}-]+)['\"`]")

endpoint_to_method: dict[str, str] = {}
current = None
for line in api_ts.splitlines():
    m = method_start.match(line)
    if m:
        current = m.group(1)
    for pm in path_in_api.finditer(line):
        if current:
            endpoint_to_method.setdefault(norm(pm.group(1)), current)

# 调用方判定必须看**全部非 test 前端文件**，不能只看 `api.<name>` 包装：
# custom/assistant/client.ts 等多处扩展模块自带 fetch（"不修改核心 api.ts" 优先），
# 只认 api.* 会把在用的端点误判成死代码。
callers: dict[str, set[str]] = {}
for p in list(FE_ROOT.rglob('*.ts')) + list(FE_ROOT.rglob('*.tsx')):
    if '.test.' in p.name:
        continue
    text = p.read_text(encoding='utf-8', errors='ignore')
    rel = str(p.relative_to(FE_ROOT))
    is_api_ts = p.name == 'api.ts'
    for ep, method in endpoint_to_method.items():
        if f'api.{method}' in text:
            callers.setdefault(ep, set()).add(rel)
    if is_api_ts:
        continue   # api.ts 里的路径只是「声明」，不算调用
    for m in fe_pat.finditer(text):
        ep = norm(m.group(1))
        if ep:
            callers.setdefault(ep, set()).add(rel)

# 页面上出现但没有走 api.* 包装的裸路径调用也算 LIVE
frontend: dict[str, set[str]] = {}
for p in list(FE_ROOT.rglob('*.ts')) + list(FE_ROOT.rglob('*.tsx')):
    if '.test.' in p.name:
        continue
    text = p.read_text(encoding='utf-8', errors='ignore')
    rel = str(p.relative_to(FE_ROOT))
    for m in fe_pat.finditer(text):
        ep = norm(m.group(1))
        if ep:
            frontend.setdefault(ep, set()).add(rel)

# ── 后端：已挂载端点集合 ────────────────────────────────────────────────
prefix_re = re.compile(r'@(?:[A-Za-z0-9_.]+\.)?RequestMapping\(\s*"([^"]+)"')
# 三个易漏点（都实际踩过，各自造成假阳性）：
#   1. 全限定注解 @org.springframework.web.bind.annotation.PostMapping（5 个 Controller 混用）
#   2. 首参写成 path= 而非 value=：@GetMapping(path = "/stream", produces = ...)
#      （IntradayTspController 的 SSE 端点因此被误报缺失）
#   3. 裸 @GetMapping（无参数）= 类级路径本身，靠参数分组 optional 兜住
method_re = re.compile(
    r'@(?:[A-Za-z0-9_.]+\.)?(?:Get|Post|Put|Delete|Patch)Mapping'
    r'(?:\s*\(\s*(?:(?:value|path)\s*=\s*)?"([^"]*)")?')

backend: set[str] = set()
for p in JAVA_ROOT.rglob('*.java'):
    if 'test' in p.parts or 'target' in p.parts:
        continue
    text = p.read_text(encoding='utf-8', errors='ignore')
    for pre in (prefix_re.findall(text) or ['']):
        for m in method_re.finditer(text):
            full = (pre.rstrip('/') + '/' + (m.group(1) or '').lstrip('/')).strip('/')
            full = re.sub(r'\{[^}]*\}', '{}', full)
            if full.startswith('api/'):
                full = full[len('api/'):]
            backend.add(full)


def covered(ep: str) -> bool:
    for b in backend:
        if b == ep:
            return True
        if '{}' in b and re.match('^' + re.escape(b).replace(re.escape('{}'), '[^/]+') + '$', ep):
            return True
    return False


missing = sorted(ep for ep in frontend if not covered(ep))
live = [ep for ep in missing if callers.get(ep)]
dormant = [ep for ep in missing if not callers.get(ep)]

FAMILIES = [
    ('paper', '模拟盘（Paper Trading）'),
    ('backtest/guardian', '策略守护（Guardian）'),
    ('backtest/lab', '回测实验室（Lab）'),
    ('backtest/mining/lock', '挖掘锁（Mining Lock）'),
    ('custom/assistant', '自定义助手（Assistant）'),
    ('data/integrity', '数据完整性巡检'),
    ('data/schema', '数据 schema'),
    ('data/workload', '数据负载'),
    ('ext-data', '扩展数据表（Ext Data）'),
    ('ext-pages', '扩展页面包（Ext Pages）'),
    ('upgrade-guard', '升级守卫（Upgrade Guard）'),
    ('rps/rotation', 'RPS 轮动'),
    ('financials/analyze', '财报 AI 分析'),
    ('financials/sync', '财报同步'),
    ('stock-analysis/analyze', '个股 AI 分析'),
    ('intraday', '盘中流'),
    ('kline', 'K 线修复'),
    ('market-recap/analyze', '复盘 AI 分析'),
    ('pipeline/adj-factor', '复权因子管道'),
    ('settings', '设置中心未移植项'),
    ('strategies/ai', '策略 AI 迭代'),
    ('strategies/build', '策略构建流'),
    ('strategies/code', '策略代码'),
    ('strategies/composite', '复合策略'),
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
        '> 生成时间随每次运行变化，内容以仓库当前状态为准。',
        '',
        '## 读法',
        '',
        '| 分级 | 含义 | 处置 |',
        '|---|---|---|',
        '| **LIVE** | 有页面/组件真的调用 `api.<name>(...)`，用户点得到 | 点下去 404。真缺口，按族排期或补「如实拒绝」占位 |',
        '| **DORMANT** | 只在 `lib/api.ts` 登记、无调用方 | 当前不影响用户；一旦有页面接入即变 LIVE（埋着的雷） |',
        '',
        f'合计 **{len(missing)}** 条：LIVE {len(live)} / DORMANT {len(dormant)}。',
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
    for fam in sorted(groups, key=lambda f: (-len(groups[f]['live']), -len(groups[f]['dormant']))):
        g = groups[fam]
        lines.append(f'| {fam} | {len(g["live"])} | {len(g["dormant"])} | {len(g["live"]) + len(g["dormant"])} |')

    lines += ['', '## LIVE（有页面调用，点了就 404）', '']
    for fam in sorted(groups, key=lambda f: -len(groups[f]['live'])):
        g = groups[fam]
        if not g['live']:
            continue
        lines += [f'### {fam}', '', '| 端点 | 调用方 |', '|---|---|']
        for ep in g['live']:
            who = ', '.join(sorted(callers.get(ep, set()))[:3])
            more = '' if len(callers.get(ep, set())) <= 3 else f' 等 {len(callers[ep])} 处'
            lines.append(f'| `{ep}` | {who}{more} |')
        lines.append('')

    lines += ['## DORMANT（仅 api.ts 声明）', '']
    for fam in sorted(groups, key=lambda f: groups[f]['dormant'] and -len(groups[f]['dormant']) or 0):
        g = groups[fam]
        if not g['dormant']:
            continue
        lines += [f'### {fam}', '']
        for ep in g['dormant']:
            lines.append(f'- `{ep}`')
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

if '--check' in sys.argv:
    # CI 守线模式：LIVE 清单不得超出已登记基线（新出现 = 有页面接了未实现的端点）。
    # DORMANT 不设防——api.ts 声明属上游形状，接入前不影响用户。
    import json
    baseline_path = ROOT / 'docs/upstream/unported-live-baseline.json'
    current = sorted(live)
    if not baseline_path.exists():
        baseline_path.write_text(json.dumps(current, ensure_ascii=False, indent=2) + '\n',
                                 encoding='utf-8')
        print(f'基线文件已生成：{baseline_path.relative_to(ROOT)}（{len(current)} 条）')
        sys.exit(0)
    baseline = set(json.loads(baseline_path.read_text(encoding='utf-8')))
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
