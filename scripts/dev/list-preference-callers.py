"""列出 settings/preferences/* 每个端点的真实调用方（决定实现范围用）。"""
import pathlib
import sys
import io

sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding='utf-8')
sys.path.insert(0, 'scripts/dev')
import api_surface as S  # noqa: E402

FE = pathlib.Path('external/tick-stock-panel/frontend/src')
API_TS = 'lib/api.ts'
names = S.frontend_api_names((FE / API_TS).read_text(encoding='utf-8'))
texts = {str(p.relative_to(FE)): p.read_text(encoding='utf-8', errors='ignore')
         for p in list(FE.rglob('*.ts')) + list(FE.rglob('*.tsx')) if '.test.' not in p.name}

for ep in sorted(n for n in names if n.startswith('settings/preferences/')):
    callers = set()
    for rel, t in texts.items():
        if rel.replace('\\', '/') == API_TS:
            continue
        if any(f'api.{n}' in t for n in names[ep]):
            callers.add(rel)
    print(f'{"LIVE" if callers else "DEAD"}  {ep:52} {sorted(callers)[:2]}')
