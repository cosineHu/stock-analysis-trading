"""增量端点探测：本次 subtree pull（b8303417f→HEAD）新引入的前端 /api/* 调用中，
哪些后端没有对应端点——即 pull 造成的功能回退面（round 2 的 transfer/归档族、
策略池 v2 都是这个模式）。

对比基准：b8303417f:external/tick-stock-panel/frontend/... 的前端端点集合。
"""
import re
import subprocess
import pathlib

ROOT = pathlib.Path(__file__).resolve().parents[2]
BASE = 'b8303417f'
FE_PREFIX = 'external/tick-stock-panel/frontend/src'
# 基线提交 b8303417f 是「上游仓库」的提交（subtree squash 惯例），其树根 = 上游仓根，
# 无 external/tick-stock-panel/ 前缀——取基线时须剥前缀（backport-review-2026-11-09
# 记录的同一个坑：直接对 external/... 跑 diff 会误报全量新增）。
BASE_FE_PREFIX = 'frontend/src'
JAVA_ROOT = ROOT / 'backend'

fe_pat = re.compile(r"['\"`](/api/[A-Za-z0-9_/{}.:${}-]+)['\"`]")


def norm(u):
    u = u.split('?')[0]
    u = re.sub(r'\$\{[^}]*\}', '{}', u)
    u = re.sub(r'\{[^}]*\}', '{}', u)
    return u[len('/api/'):].strip('/')


def endpoints_from(text):
    return {norm(m.group(1)) for m in fe_pat.finditer(text)}


# 基线：遍历 b8303417f 下的前端文件
base_files = subprocess.run(
    ['git', 'ls-tree', '-r', '--name-only', BASE, BASE_FE_PREFIX],
    cwd=ROOT, capture_output=True, text=True, encoding='utf-8').stdout.splitlines()
base = set()
for f in base_files:
    if not f.endswith(('.ts', '.tsx')) or '.test.' in f:
        continue
    blob = subprocess.run(['git', 'show', f'{BASE}:{f}'], cwd=ROOT,
                          capture_output=True, text=True, encoding='utf-8').stdout
    base |= endpoints_from(blob)

# 当前
cur = set()
for p in list((ROOT / FE_PREFIX).rglob('*.ts')) + list((ROOT / FE_PREFIX).rglob('*.tsx')):
    if '.test.' in p.name:
        continue
    cur |= endpoints_from(p.read_text(encoding='utf-8', errors='ignore'))

prefix_re = re.compile(r'@(?:[A-Za-z0-9_.]+\.)?RequestMapping\(\s*"([^"]+)"')
# 注解可能写成全限定形式（@org.springframework.web.bind.annotation.PostMapping）——
# 只匹配裸 @XxxMapping 会把已实现端点判成缺失（假阳性）。
method_re = re.compile(
    r'@(?:[A-Za-z0-9_.]+\.)?(?:Get|Post|Put|Delete|Patch)Mapping'
    r'(?:\s*\(\s*(?:(?:value|path)\s*=\s*)?"([^"]*)")?')
be = set()
for p in JAVA_ROOT.rglob('*.java'):
    if 'test' in p.parts or 'target' in p.parts:
        continue
    text = p.read_text(encoding='utf-8', errors='ignore')
    for pre in (prefix_re.findall(text) or ['']):
        for m in method_re.finditer(text):
            tail = m.group(1) or ''
            full = (pre.rstrip('/') + '/' + tail.lstrip('/')).strip('/')
            full = re.sub(r'\{[^}]*\}', '{}', full)
            if full.startswith('api/'):
                full = full[len('api/'):]
            be.add(full)


def covered(ep):
    for b in be:
        if b == ep:
            return True
        if '{}' in b and re.match('^' + re.escape(b).replace(re.escape('{}'), '[^/]+') + '$', ep):
            return True
    return False


added = cur - base
print(f'基线端点 {len(base)}  当前 {len(cur)}  新增 {len(added)}')
missing_added = sorted(e for e in added if not covered(e))
print(f'\n=== 本次 pull 新增但后端缺失（{len(missing_added)}） ===')
for e in missing_added:
    print(' ', e)
