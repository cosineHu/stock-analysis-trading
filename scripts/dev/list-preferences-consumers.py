"""列出 Preferences 的每个字段在前端被哪些文件消费（true = 持久化后界面真会变）。"""
import pathlib
import re
import sys
import io

sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding='utf-8')

FE = pathlib.Path('external/tick-stock-panel/frontend/src')
API_TS = FE / 'lib/api.ts'

iface = re.search(r'export interface Preferences \{(.*?)\n\}', API_TS.read_text(encoding='utf-8'), re.S)
fields = re.findall(r'^\s{2}([a-z0-9_]+)\??:', iface.group(1), re.M)

files = {str(p.relative_to(FE)): p.read_text(encoding='utf-8', errors='ignore')
         for p in list(FE.rglob('*.ts')) + list(FE.rglob('*.tsx'))
         if '.test.' not in p.name and p.name != 'api.ts'}

print(f'Preferences 字段 {len(fields)} 个\n')
for f in fields:
    # prefs?.f / prefs.data?.f / prefs.f
    pat = re.compile(r'\bprefs(?:\??\.data)?\??\.' + re.escape(f) + r'\b')
    hits = sorted(rel for rel, t in files.items() if pat.search(t))
    # 也检查 preferences 别名
    pat2 = re.compile(r'\bpreferences(?:\??\.data)?\??\.' + re.escape(f) + r'\b')
    hits += sorted(rel for rel, t in files.items() if pat2.search(t) and rel not in hits)
    print(f'{"READ " if hits else "-----"} {f:38} {", ".join(hits[:3])}')
