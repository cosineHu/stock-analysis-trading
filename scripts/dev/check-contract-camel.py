#!/usr/bin/env python3
"""契约键纪律守线：控制器返回面可达的 record 不得出现未映射的 camelCase 组件。

**为什么需要静态守卫**：AGENTS.md 首条工程约定已记「M7/M8 三次实测」——Jackson3 按
accessor 名序列化，record 组件写 `missingRateBps` 就直接输出 `missingRateBps`，偏离
snake 契约。这类漂移在编译期、FlowTest（测试照抄同一份 record 的键名即自洽通过）、
tsc、e2e 形状断言里**全都看不出来**。守卫必须钉一个独立事实：「组件名里有没有大写
字母」是源码事实，与实现者的意图无关——这正是 M106「工具自洽≠工具正确」的反面。

**扫描面（M122 起双面）**：
- **返回面**：`@RestController` 文件的**方法返回类型**（`public <T> name(` 的 `<T>`，含
  `SingleResponse<...>` 等泛型的类型实参），再按组件类型名**递归**展开同仓 record。
- **请求体**（M122）：同一控制器里 `@RequestBody <T>` 的类型实参同样递归展开——
  M110 实证这类漂移在**反序列化方向**同样致命（`event_type` 落到组件 `eventType`
  上全是 null，移动端保存通知路由恒失败 NOTIFY-005），而返回面守卫对它零覆盖。
  请求面基线独立成档（`docs/api-contract-camel-request-baseline.json`），「只减不增」
  按档生效——不与返回面欠债混算。
- **Map 投影型响应不在此静态面内**（键是运行时字面量），由 FlowTest 逐键钉住。
  不要因为本守卫绿就以为 Map 投影也验过了——两回事。

**豁免**：`ALLOW` 每项必须写非空理由，且只豁免具体 `Type#component`，不做整类
豁免。当前三项都是**既有契约形态**（两端前端已在消费），改名即破消费面。

**基线棘轮（`docs/api-contract-camel-baseline.json`）**：存量漂移是**已接受的欠债**
（M110 之前就存在、有 FlowTest 按 camel 锁着、改造属于另一个批次），批得下来但
不能靠「一直有人记得」。故存量进基线：`--check` 只对**新增**条目失败，`--write-baseline`
显式重写并打印差量（口径变更必须留痕，不能随 --check 隐式发生——与
unported-live-baseline.json 同一套做法）。**基线清空是目标**：每批顺带修几条，
基线只会缩不会涨。
"""

from __future__ import annotations

import json
import re
import sys
from dataclasses import dataclass, field
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
BACKEND = ROOT / 'backend'
BASELINE = ROOT / 'docs' / 'api-contract-camel-baseline.json'
REQUEST_BASELINE = ROOT / 'docs' / 'api-contract-camel-request-baseline.json'
BS = chr(92)          # 反斜杠（避免源码里的转义字面量被外部管道改写）

# 有意的 camelCase 契约（改名即破坏消费者；由 FlowTest 逐键锁定）
ALLOW: dict[str, str] = {
    'SessionItem#createdAt':
        '助手 /sessions 是 camelCase 契约面（M10b 明定）：移动端 assistantSessions.ts '
        '与桌面 sessionsMerge.ts 都按 createdAt 消费，AssistantApiFlowTest 还反向断言'
        '「不得回 snake_case」——改成 snake 会让那条断言先绿后错',
    'AssistantSessions#activeId':
        '同上：activeId 是 camelCase 契约键（PUT 必须接受它，否则静默丢活跃会话）',
    'SignalOptions#maxDays':
        '自定义信号条件编辑器枚举面是 TSP 契约镜像：vendor ConditionEditor/'
        'CustomSignalDialog 直接读 options.maxDays，改名即破 vendor 零改动约束',
}


@dataclass
class Component:
    type_name: str
    name: str
    annotated: bool


@dataclass
class Record:
    name: str
    file: str
    components: list[Component] = field(default_factory=list)


def strip_comments(text: str) -> str:
    """去注释（保留字符串内容与换行位置）。"""
    out: list[str] = []
    i, n = 0, len(text)
    while i < n:
        c = text[i]
        if c in '"\'':
            quote = c
            out.append(c)
            i += 1
            while i < n:
                if text[i] == BS and i + 1 < n:
                    out.append(text[i:i + 2])
                    i += 2
                    continue
                out.append(text[i])
                if text[i] == quote:
                    i += 1
                    break
                i += 1
            continue
        if text.startswith('//', i):
            j = text.find('\n', i)
            j = n if j < 0 else j
            out.append(' ' * (j - i))
            i = j
            continue
        if text.startswith('/*', i):
            j = text.find('*/', i + 2)
            j = n if j < 0 else j + 2
            out.append(''.join('\n' if ch == '\n' else ' ' for ch in text[i:j]))
            i = j
            continue
        out.append(c)
        i += 1
    return ''.join(out)


def split_components(body: str) -> list[str]:
    parts: list[str] = []
    depth, cur = 0, ''
    for ch in body:
        if ch in '<([':
            depth += 1
        elif ch in '>)]':
            depth -= 1
        if ch == ',' and depth == 0:
            parts.append(cur)
            cur = ''
        else:
            cur += ch
    if cur.strip():
        parts.append(cur)
    return parts


def parse_records_text(text: str, rel: str) -> list[Record]:
    """源码文本 → Record 列表（纯函数，pytest 直测）。"""
    text = strip_comments(text)
    records: list[Record] = []
    for m in re.finditer(r'\brecord\s+(\w+)\s*\(', text):
        name = m.group(1)
        depth, i = 1, m.end()
        while i < len(text) and depth:
            if text[i] == '(':
                depth += 1
            elif text[i] == ')':
                depth -= 1
            i += 1
        body = text[m.end():i - 1]
        rec = Record(name, rel)
        for part in split_components(body):
            annotated = '@JsonProperty' in part
            names = re.findall(r'\b([A-Za-z_]\w*)\b', part)
            if not names:
                continue
            comp_name = names[-1]
            type_name = names[-2] if len(names) >= 2 else ''
            rec.components.append(Component(type_name, comp_name, annotated))
        records.append(rec)
    return records


def parse_records(path: Path, rel: str) -> list[Record]:
    return parse_records_text(path.read_text(encoding='utf-8', errors='ignore'), rel)


def controller_response_types_text(text: str) -> set[str]:
    """控制器源码 → 方法返回类型里出现的类型名集合（含泛型实参）。"""
    text = strip_comments(text)
    names: set[str] = set()
    for m in re.finditer(r'\bpublic\s+([\w.<>, ?\[\]]+?)\s+\w+\s*\(', text):
        for tok in re.findall(r'\b([A-Z]\w*)\b', m.group(1)):
            names.add(tok)
    return names


def controller_request_types_text(text: str) -> set[str]:
    """控制器源码 → @RequestBody 类型名集合（含泛型实参；M122 请求面 roots）。
    注解属性（如 `(required = false)`）不挡类型抽取。"""
    text = strip_comments(text)
    names: set[str] = set()
    for m in re.finditer(r'@RequestBody(?:\([^)]*\))?\s+([\w.<>, ?\[\]]+?)\s+\w+\s*[),]', text):
        for tok in re.findall(r'\b([A-Z]\w*)\b', m.group(1)):
            names.add(tok)
    return names


def reachable_violations(records: list[Record], roots: set[str]
                         ) -> tuple[list[tuple[str, str, str]], int]:
    """从 roots 递归展开 record 依赖，返回 (违规列表, 检查到的 record 数)。

    同名 record 跨模块真实存在（TestResult/ProbeResult 各两份、字段不同），
    故按「文件#名」建键、按简单名索引——否则先见到的那份会把另一份整段掩掉，
    新加的同名 record 检不出来（守卫自身的假绿面）。
    """
    by_simple: dict[str, list[str]] = {}
    keyed: dict[str, Record] = {}
    for rec in records:
        key = f'{rec.file}#{rec.name}'
        # 同一文件里同名 record 不合法（Java 不允许），直接覆盖不影响正确性
        keyed[key] = rec
        by_simple.setdefault(rec.name, []).append(key)

    visited: set[str] = set()
    queue: list[str] = []
    for name in roots:
        queue.extend(by_simple.get(name, []))
    out: list[tuple[str, str, str]] = []
    while queue:
        key = queue.pop()
        if key in visited:
            continue
        visited.add(key)
        rec = keyed[key]
        for comp in rec.components:
            if comp.annotated:
                continue
            if any(ch.isupper() for ch in comp.name) and f'{rec.name}#{comp.name}' not in ALLOW:
                out.append((rec.name, comp.name, rec.file))
            if comp.type_name in by_simple:
                queue.extend(k for k in by_simple[comp.type_name] if k not in visited)
    return out, len(visited)


def controller_response_types(path: Path) -> set[str]:
    return controller_response_types_text(
        path.read_text(encoding='utf-8', errors='ignore'))


def controller_request_types(path: Path) -> set[str]:
    return controller_request_types_text(
        path.read_text(encoding='utf-8', errors='ignore'))


def scan() -> tuple[dict[str, Record], list[tuple[str, str, str]],
                    list[tuple[str, str, str]], int]:
    records: dict[str, Record] = {}
    all_records: list[Record] = []
    controllers: list[Path] = []
    sources: list[Path] = []
    for module in sorted(BACKEND.iterdir()):
        main = module / 'src' / 'main' / 'java'
        if main.is_dir():
            sources.extend(main.rglob('*.java'))
    for path in sources:
        rel = str(path.relative_to(ROOT))
        text = path.read_text(encoding='utf-8', errors='ignore')
        for rec in parse_records(path, rel):
            records[f'{rel}#{rec.name}'] = rec
            all_records.append(rec)
        if '@RestController' in text:
            controllers.append(path)

    roots: set[str] = set()
    req_roots: set[str] = set()
    for path in controllers:
        roots |= controller_response_types(path)
        req_roots |= controller_request_types(path)

    violations, checked = reachable_violations(all_records, roots)
    req_violations, req_checked = reachable_violations(all_records, req_roots)
    # 请求面可达集是返回面可达集的子集形态不成立（两方向可达的 record 各有独占），
    # 故分开计检查数、分开出报告，但 checked 汇总下限仍按返回面判抽取器活性。
    return records, violations, req_violations, checked + req_checked


def check_side(label: str, violations: list[tuple[str, str, str]],
               baseline_path: Path, write: bool, check: bool) -> int:
    """单面基线棘轮：返回面 / 请求面共用一套口径（分开建档，欠债不混算）。"""
    current = sorted({f'{typ}#{comp}' for typ, comp, _ in violations})

    if write:
        old = set(json.loads(baseline_path.read_text(encoding='utf-8'))) \
            if baseline_path.exists() else set()
        baseline_path.write_text(
            json.dumps(current, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
        print(f'基线已重写：{baseline_path.relative_to(ROOT)}（{len(old)} → {len(current)}）')
        added = sorted(set(current) - old)
        fixed = sorted(old - set(current))
        for lbl, items in (('新增（须解释为什么接受）', added),
                           ('已修正（可从基线删除，本次一并写掉）', fixed)):
            if items:
                print(f'  {lbl} {len(items)}：')
                for it in items:
                    print('   ', it)
        return 0

    baseline = set()
    if baseline_path.exists():
        baseline = set(json.loads(baseline_path.read_text(encoding='utf-8')))

    fixed = sorted(baseline - set(current))
    new = [v for v in violations if f'{v[0]}#{v[1]}' not in baseline]

    if fixed:
        print(f'[{label}] 已修正 {len(fixed)} 条（请从基线删除，`--write-baseline` 会一并写掉）：')
        for it in fixed:
            print('  -', it)

    if new:
        print(f'\n[{label}] 新增未映射 camelCase 契约键 {len(new)} 处（基线外）：')
        for typ, comp, file in new:
            print(f'  + {typ}#{comp}  ← {file}')
        print('\n修法：给组件加 @JsonProperty("snake_case")，或在 ALLOW 里写非空理由。')
        return 1 if check else 0

    print(f'[{label}] OK: 无基线外新增（存量 {len(baseline)} 条已登记）')
    return 0


def main() -> int:
    check = '--check' in sys.argv
    records, violations, req_violations, checked = scan()
    print(f'契约面可达 record：{len(records)} 个定义；返回面+请求面递归展开共检查 {checked} 次')
    if checked < 20:
        print(f'只展开到 {checked} 次——抽取器大概率失效（返回/请求类型形态变了？）')
        return 1 if check else 0

    rc = check_side('返回面', violations, BASELINE, '--write-baseline' in sys.argv, check)
    rr = check_side('请求面', req_violations, REQUEST_BASELINE, '--write-baseline' in sys.argv, check)
    return max(rc, rr)


if __name__ == '__main__':
    sys.exit(main())