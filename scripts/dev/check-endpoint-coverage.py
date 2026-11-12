"""一次性端点对表：vendor 前端 /api/* 调用 vs Java 后端已挂载端点。

目的：本轮两次踩到「vendor 前端已调、后端没有 → 功能失效」（transfer/归档族、
策略池 v2）。此脚本把差异面一次性列全，避免逐族发现。
"""
import re
import pathlib

ROOT = pathlib.Path(__file__).resolve().parents[2]
FE_ROOT = ROOT / 'external/tick-stock-panel/frontend/src'
JAVA_ROOT = ROOT / 'backend'

fe_pat = re.compile(r"['\"`](/api/[A-Za-z0-9_/{}.:${}-]+)['\"`]")
fe = set()
for p in list(FE_ROOT.rglob('*.ts')) + list(FE_ROOT.rglob('*.tsx')):
    if '.test.' in p.name:
        continue
    text = p.read_text(encoding='utf-8', errors='ignore')
    for m in fe_pat.finditer(text):
        u = m.group(1).split('?')[0]
        u = re.sub(r'\$\{[^}]*\}', '{}', u)
        u = re.sub(r'\{[^}]*\}', '{}', u)
        fe.add(u[len('/api/'):].strip('/'))

prefix_re = re.compile(r'@(?:[A-Za-z0-9_.]+\.)?RequestMapping\(\s*"([^"]+)"')
# 注解可能写成全限定形式（@org.springframework.web.bind.annotation.PostMapping）——
# AuthTspController 等 5 个 Controller 混用两种写法，只匹配裸 @XxxMapping 会把
# 已实现端点判成缺失（假阳性 22 处）。
method_re = re.compile(
    r'@(?:[A-Za-z0-9_.]+\.)?(?:Get|Post|Put|Delete|Patch)Mapping'
    r'(?:\s*\(\s*(?:(?:value|path)\s*=\s*)?"([^"]*)")?')
be = set()
for p in JAVA_ROOT.rglob('*.java'):
    if 'test' in p.parts or 'target' in p.parts:
        continue
    text = p.read_text(encoding='utf-8', errors='ignore')
    prefixes = prefix_re.findall(text) or ['']
    for pre in prefixes:
        for m in method_re.finditer(text):
            tail = m.group(1) or ''   # 裸 @GetMapping = 类级路径本身
            full = (pre.rstrip('/') + '/' + tail.lstrip('/')).strip('/')
            full = re.sub(r'\{[^}]*\}', '{}', full)
            # 两侧统一到「去掉 /api/ 前缀」的相对形
            if full.startswith('api/'):
                full = full[len('api/'):]
            be.add(full)

print(f'frontend endpoints: {len(fe)}')
print(f'backend endpoints:  {len(be)}')

# 匹配：后端路径模式（{} 通配）能否覆盖前端路径
def covered(ep):
    for b in be:
        if b == ep:
            return True
        if '{}' in b:
            rx = '^' + re.escape(b).replace(re.escape('{}'), '[^/]+') + '$'
            if re.match(rx, ep):
                return True
    return False

missing = sorted(e for e in fe if not covered(e))
print(f'\n=== 前端调用但后端无端点（{len(missing)}） ===')
for e in missing:
    print(' ', e)
