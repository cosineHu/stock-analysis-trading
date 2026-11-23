"""端点面对表的核心抽取逻辑——三个 dev 脚本共用。

## 为什么要独立成模块

三个脚本（`check-endpoint-coverage.py` / `check-pull-endpoint-delta.py` /
`unported-endpoints-report.py`）历史上各自手抄了一份正则，于是**同一个 bug 修三次、
漏三次**。本模块是唯一实现，三者都从这儿 import。

## 前端侧：为什么不能只用正则

路径写在 TS 模板字符串里，插值可以是任意表达式：

    `/api/ext-data/${encodeURIComponent(id)}/series?field=${encodeURIComponent(f)}`
    `/api/paper/orders${q ? `?${q}` : ''}`

历史正则 `['\"`](/api/[A-Za-z0-9_/{}.:${}-]+)['\"`]` 的字符类**不含圆括号**，
于是 `${encodeURIComponent(id)}` 让整条字面量作废——`lib/api.ts` 里这种插值有
100 处，覆盖 `/financials/metrics`、`/ext-data/{}/series`、
`/backtest/strategy/runs/{}/evidence` 等大量真实调用面。它们一直被算作「不存在」，
所以缺口数长期偏低（漏报比误报更危险：已经实现的面会被当成没做）。

改用字符扫描而不是正则：先剥注释，再从每个 `/api/` 起点按允许字符前进，
遇到 `${...}`（配平花括号，注意嵌套模板与引号）折成 `{}`。

**插值紧跟非 `/` 字符 = query 后缀**：前端口径是路径段之间必有 `/`，
`` `/api/alerts${s ? `?${s}` : ''}` `` 里的插值只能是查询串，必须截断，
否则会造出 `alerts{}` 这种不存在的端点。

## 后端侧

注解有三种写法都要认（每一种都真实踩过）：

1. 全限定 `@org.springframework.web.bind.annotation.PostMapping`（5 个 Controller 混用）
2. 首参写 `path =` 而非 `value =`（`IntradayTspController` 的 SSE 端点因此被误报）
3. 裸 `@GetMapping`（无参数）= 类级路径本身
"""
from __future__ import annotations

import pathlib
import re

# ── 前端 ────────────────────────────────────────────────────────────────
_LITERAL = set('abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_/-.')
# `/api/` 前一个字符是这些 = 绝对 URL 的主机名部分（`https://x.com/api/v4`），不是本地端点
_HOST_TAIL = set('abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789.-')


def _string_spans(text: str) -> str:
    """把「字符串字面量之外」的字符全部替换成空格（换行保留）。

    为什么必须这样：`/api/` 也会出现在 JSX 正文与 JSDoc 里——

        <span>/api/openapi.json?tier=a</span>
        * 数据: GET /api/sector-rotation (全量分钟聚合...)

    旧正则因为要求「引号紧贴路径两端」天然排除了这些，字符扫描则会把它们当成
    端点。剥成空格后，扫描只在字面量内命中，等价于旧口径的严格性。
    注释（`//` `/* */`）同样在此被清空。
    """
    out = []
    i, n = 0, len(text)
    quote = None
    while i < n:
        c = text[i]
        if quote:
            out.append(c)
            if c == '\\' and i + 1 < n:
                out.append(text[i + 1])
                i += 2
                continue
            if c == quote:
                quote = None
            i += 1
            continue
        if c in '\'"`':
            quote = c
            out.append(c)
            i += 1
            continue
        if c == '/' and i + 1 < n:
            nxt = text[i + 1]
            if nxt == '/':
                while i < n and text[i] != '\n':
                    i += 1
                continue
            if nxt == '*':
                i += 2
                while i < n and not (text[i] == '*' and i + 1 < n and text[i + 1] == '/'):
                    if text[i] == '\n':
                        out.append('\n')
                    i += 1
                i += 2
                continue
        out.append('\n' if c == '\n' else ' ')
        i += 1
    return ''.join(out)


def strip_comments(text: str) -> str:
    """兼容旧接口：等价于 `_string_spans`（注释与正文都清空，仅保留字面量）。

    保留此名是因为 `check-pull-endpoint-delta.py` 需要在**任意文本片段**上工作
    （它从 `git show` 取 blob，不做位置映射），语义一致即可。
    """
    return _string_spans(text)


def _skip_interpolation(text: str, i: int) -> int:
    """text[i:i+2] == '${'。返回配平 `}` 之后的位置。"""
    depth = 0
    n = len(text)
    j = i + 1
    while j < n:
        c = text[j]
        if c == '{':
            depth += 1
        elif c == '}':
            depth -= 1
            if depth == 0:
                return j + 1
        elif c in '\'"`':
            q = c
            j += 1
            while j < n:
                if text[j] == '\\':
                    j += 2
                    continue
                if text[j] == q:
                    break
                j += 1
        j += 1
    return n


def _read_path(text: str, start: int) -> str:
    out = []
    i, n = start, len(text)
    while i < n:
        c = text[i]
        if c == '$' and i + 1 < n and text[i + 1] == '{':
            if out and out[-1] != '/':
                break          # query/fragment 后缀，路径到此为止
            i = _skip_interpolation(text, i)
            out.append('{}')
            continue
        if c == '{':
            j = text.find('}', i + 1)
            i = (j + 1) if j != -1 else n
            out.append('{}')
            continue
        if c == ':':
            j = i + 1
            while j < n and (text[j].isalnum() or text[j] == '_'):
                j += 1
            if j > i + 1:
                out.append('{}')
                i = j
                continue
        if c in _LITERAL:
            out.append(c)
            i += 1
            continue
        # M100：字符串拼接续读——`'/api/a/' + encodeURIComponent(x) + '/license'`。
        # 不续读会把整族路径都截成 `/api/a`，下游按方法配对时同一个裸路径既算
        # GET 又算 POST，报出「POST /api/a 未移植」的假缺口（真实上游没有该组合）。
        # `i` 此刻正指向**闭合引号**（内容已被 _LITERAL 分支消费完）。
        # 循环吃「+ 表达式 + '字面量'」链，直到链断（`,` / `)` / 行尾等）。
        if c in ("'", '"', '`'):
            i += 1
            while True:
                m = re.match(r'\s*\+\s*[^+\'"]{1,120}?\s*\+\s*([\'"`])', text[i:])
                if not m:
                    break
                quote = m.group(1)
                seg_start = i + m.end()
                seg_end = text.find(quote, seg_start)
                if seg_end < 0:
                    break
                literal = text[seg_start:seg_end]
                if out and out[-1] != '/' and not literal.startswith('/'):
                    out.append('/')
                out.append('{}')
                out.append(literal)
                i = seg_end + 1
            continue
        break
    return ''.join(out)


def normalize(raw: str) -> str:
    """`/api/a/{}/b?x=1` → `a/{}/b`（剥 /api 前缀与 query/fragment，{} 收敛）。"""
    u = raw.split('?')[0].split('#')[0]
    u = re.sub(r'\{[^}]*\}', '{}', u)
    for prefix in ('/api/', 'api/'):
        if u.startswith(prefix):
            u = u[len(prefix):]
            break
    return u.strip('/')


def iter_api_paths(text: str) -> list[str]:
    """源码里出现的归一化 API 路径（插值段折成 `{}`），去重保序。

    **M100：定位用 cleaned，读取用原文。** `strip_comments`（`_string_spans`）把
    字面量之外的字符全抹成空格——这对「排除 JSX/注释噪音」是必要的，但它也抹掉
    了拼接链里的 `+`：

        '/api/a/' + encodeURIComponent(x) + '/license'
        → 清理后 "  '/api/a/'                              '/license'    "

    于是 `_read_path` 的拼接续读逻辑（依赖 `+` 判定）在 cleaned 上永远不触发，
    整族路径都被截成 `/api/a`——下游按方法配对时同一个裸路径既算 GET 又算 POST，
    报出「POST /api/a 未移植」的假缺口（真实上游没有该组合，M100 实测）。

    修法：cleaned 只用来**定位** `/api/` 的起点（保证不在 JSX/注释里），实际
    读取交给原文（`+` 完好，拼接链可续）。
    """
    cleaned = strip_comments(text)
    out: list[str] = []
    seen: set[str] = set()
    idx = cleaned.find('/api/')
    while idx != -1:
        prev = cleaned[idx - 1] if idx else ''
        if prev in _HOST_TAIL:
            idx = cleaned.find('/api/', idx + 5)   # 绝对 URL，非本地端点
            continue
        # 原文与 cleaned 长度一致（_string_spans 只换字符不增删），索引可直接复用
        raw_ep = _read_path(text, idx) if len(text) == len(cleaned) else _read_path(cleaned, idx)
        ep = normalize(raw_ep)
        if ep and ep != 'api' and not re.search(r'[\s<>（），。:：,;]', ep) and ep not in seen:
            seen.add(ep)
            out.append(ep)
        idx = cleaned.find('/api/', idx + 5)
    return out


def frontend_endpoints(fe_root: pathlib.Path) -> dict[str, set[str]]:
    """遍历前端源码：端点 → 引用它的文件（相对 fe_root）。

    注意 `lib/api.ts` 里的路径只是**声明**，调用方判定由调用方自己排除
    （见 unported-endpoints-report.py）。
    """
    found: dict[str, set[str]] = {}
    for p in list(fe_root.rglob('*.ts')) + list(fe_root.rglob('*.tsx')):
        if '.test.' in p.name:
            continue
        rel = str(p.relative_to(fe_root))
        for ep in iter_api_paths(p.read_text(encoding='utf-8', errors='ignore')):
            found.setdefault(ep, set()).add(rel)
    return found


def frontend_calls(fe_root: pathlib.Path) -> dict[str, dict[str, set[str]]]:
    """端点 → {HTTP 方法 → 引用它的文件}。方法未知时键为 `'*'`。

    方法来源两处，按文件判断：

    - `lib/api.ts`：按方法定义块切分（见 `frontend_api_methods`）——全站 262 个
      显式 `method:` 都在这里，是唯一可靠来源。
    - 其它文件（自建 fetch 的扩展模块）：不从调用点猜动词，登记为 `'*'`，
      比对时放宽为「任一动词命中即算覆盖」。宁可漏报一个缺口，也不要伪造一个
      不存在的缺口——伪造缺口会让人去「修」已经能用的端点。

    **为什么必须带方法**：`GET /api/settings/preferences/{name}` 存在，不代表
    `PUT /api/settings/preferences/quote-interval` 存在。只比路径的话，46 个偏好
    写开关（全站绝大部分设置项）会被这一个 GET 通配全部判成「已实现」。
    """
    out: dict[str, dict[str, set[str]]] = {}
    for p in list(fe_root.rglob('*.ts')) + list(fe_root.rglob('*.tsx')):
        if '.test.' in p.name:
            continue
        rel = str(p.relative_to(fe_root))
        text = p.read_text(encoding='utf-8', errors='ignore')
        if rel.replace('\\', '/').endswith('lib/api.ts'):
            for ep, verbs in frontend_api_methods(text).items():
                bucket = out.setdefault(ep, {})
                for v in verbs:
                    bucket.setdefault(v, set()).add(rel)
            continue
        for ep in iter_api_paths(text):
            out.setdefault(ep, {}).setdefault('*', set()).add(rel)
    return out


# ── 后端 ────────────────────────────────────────────────────────────────
PREFIX_RE = re.compile(r'@(?:[A-Za-z0-9_.]+\.)?RequestMapping\(\s*"([^"]+)"')
# M41：捕获整个参数体再拆路径——旧正则只认单字符串形态，`@GetMapping({"/m", "/m/"})`
# 数组形态会匹配成裸注解（路径丢失，产出空路径幽灵键，真实端点双双不可见）。
_METHOD_ANN = re.compile(
    r'@(?:[A-Za-z0-9_.]+\.)?(Get|Post|Put|Delete|Patch)Mapping'
    r'\s*(?:\(\s*(?:(?:value|path)\s*=\s*)?([^)]*)\s*\))?')

_VERB_FROM_ANN = {'Get': 'GET', 'Post': 'POST', 'Put': 'PUT',
                  'Delete': 'DELETE', 'Patch': 'PATCH'}


def backend_endpoints(java_root: pathlib.Path) -> set[tuple[str, str]]:
    """后端已挂载端点：(HTTP 方法, 归一化路径)。

    **必须带方法**：`GET /api/ext-data`（列表）与 `POST /api/ext-data`（新建）是
    两个端点；只比路径会把其中一个当成「已覆盖」。同理 `GET /api/ext-data/{id}`
    存在不代表 `PUT /api/ext-data/{id}` 存在。
    """
    out: set[tuple[str, str]] = set()
    for p in java_root.rglob('*.java'):
        if 'test' in p.parts or 'target' in p.parts:
            continue
        text = p.read_text(encoding='utf-8', errors='ignore')
        for pre in (PREFIX_RE.findall(text) or ['']):
            for m in _METHOD_ANN.finditer(text):
                verb = _VERB_FROM_ANN[m.group(1)]
                args = (m.group(2) or '').strip()
                if args.startswith('{') and args.endswith('}'):
                    args = args[1:-1]
                # 数组形态逐元素拆路径；裸注解/空参 = 类前缀本身。
                # 只收空串与 '/' 开头——consumes/produces 等非路径属性不是端点
                candidates = ([s.strip().strip('"\'') for s in args.split(',')
                               if not s.strip() or s.strip().startswith(('"', '{'))]
                              if args else [''])
                candidates = [c for c in candidates
                              if c == '' or c.startswith('/')]
                for path in candidates:
                    full = (pre.rstrip('/') + '/' + path.lstrip('/')).strip('/')
                    full = re.sub(r'\{[^}]*\}', '{}', full)
                    if full.startswith('api/'):
                        full = full[len('api/'):]
                    out.add((verb, full))
    return out


# 前端侧方法推断：`request(..., { method: 'PUT' })` 显式；否则按方法名前缀猜。
# 前缀不是可靠信号，只用于「显式缺省 = GET」这一条；猜不到的一律按 ANY 放宽，
# 宁可漏报缺口也不要伪造缺口（伪造缺口会把已有实现当成没做）。
_FE_METHOD_RE = re.compile(r"method:\s*['\"](GET|POST|PUT|DELETE|PATCH)['\"]")
# 方法定义行。必须容纳 `async name:` / `async *name:`（async generator）——
# 漏掉这两种会把整段 async 方法与上一个方法并成一块，路径和方法记到错误的方法名上：
# `async *financialAnalyzeStream` 于是被算成 financialReportDelete 的第二个动作，
# 报出「DELETE /api/financials/analyze」这种不存在的端点。
_FE_METHOD_START = re.compile(r'^\s{2}(?:async\s+\*?\s*)?(\w+)\s*[:(]', re.M)


def frontend_api_blocks(api_ts_text: str) -> list[tuple[str, list[str], set[str]]]:
    """把 `lib/api.ts` 切成 [(方法名, [端点...], {动词...})]。

    **必须按块切，不能逐行**：路径常写在箭头函数体的下一行——

        paperAccount: (id: string) =>
          request<PaperAccount>(`/api/paper/account?...`, { method: 'POST' }),

    逐行扫描会把路径挂到上一个方法名上，全站只认出 30/262 个。
    块边界取 `^  name: (`（两个空格缩进的方法定义）。

    **M100 修：verbs 按 `request(...)` 调用边界配对，不能整块取并集。**
    块是「本方法起点 → 下个方法起点」，中间可能夹着多行路径声明：

        engineReleaseCandidates: () => request<...>('/api/engine-extension-packages', ...),
        engineLicenses: () => request<...>('/api/engine-licenses', ...),
        createEngineIdentity: () => request<...>('/api/engine-licenses/identity', { method: 'POST' }),

    第一块里含后两行的 `method: 'POST'`，整块取并集就把 GET 的
    `/api/engine-extension-packages` 也标成 POST → 报出「POST 未移植」的假缺口
    （真实上游只有 GET）。

    修法：把块按 `request(` 切成若干「单次调用片段」，每片内的路径与该方法
    声明配对。片段内无 `method:` → GET（既有缺省）。比「按路径末段就近找」
    稳：含 `{}` 的路径归一后找不到原文，而 `request(` 是可靠的分隔符。
    """
    out: list[tuple[str, list[str], set[str]]] = []
    starts = [m for m in _FE_METHOD_START.finditer(api_ts_text)]
    for i, m in enumerate(starts):
        begin = m.start()
        end = starts[i + 1].start() if i + 1 < len(starts) else len(api_ts_text)
        block = api_ts_text[begin:end]
        eps = iter_api_paths(block)
        if not eps:
            out.append((m.group(1), [], set()))
            continue
        # 按 `request(` 切片；每片内的路径与该片方法声明配对
        verbs: set[str] = set()
        calls = re.split(r'\brequest\s*[<(]', block)
        for call in calls[1:] or [block]:
            seg_eps = iter_api_paths(call)
            if not seg_eps:
                continue
            found = set(_FE_METHOD_RE.findall(call))
            verbs.update(found or {'GET'})
        out.append((m.group(1), eps, verbs or {'GET'}))
    return out


def frontend_api_methods(api_ts_text: str) -> dict[str, set[str]]:
    """`lib/api.ts` 里「路径 → 该路径被用到的 HTTP 方法集合」。

    一个路径可能被多个方法用到（`custom-signals` 既 GET 又 POST），所以是集合。
    """
    out: dict[str, set[str]] = {}
    for _name, eps, verbs in frontend_api_blocks(api_ts_text):
        for ep in eps:
            out.setdefault(ep, set()).update(verbs)
    return out


def frontend_api_names(api_ts_text: str) -> dict[str, set[str]]:
    """`lib/api.ts` 里「路径 → 暴露它的方法名集合」（供调用方判定）。"""
    out: dict[str, set[str]] = {}
    for name, eps, _verbs in frontend_api_blocks(api_ts_text):
        for ep in eps:
            out.setdefault(ep, set()).add(name)
    return out


def _segments(path: str) -> list[str]:
    return [s for s in path.split('/') if s]


def _seg_match(cand: str, target: str) -> bool:
    """单段匹配：相等，或任一侧是 `{}`。

    前端 `{}` 的语义在静态文本里**不可判定**——同一个形状既是
    `` `${encodeURIComponent(id)}` ``（值），也可能是
    `` `${archived ? 'archive' : 'unarchive'}` ``（字面量三选一）。所以两侧都当
    通配。真正的区分工作交给 HTTP 方法校验：`ext-data/{}` 用 PUT，后端只有
    `GET ext-data/detect-url`，动词不符 → 仍然算缺口，不会假覆盖。
    """
    return cand == target or cand == '{}' or target == '{}'


def covered(ep: str, backend: set[tuple[str, str]], method: str | None = None) -> bool:
    """前端端点是否被某个后端端点覆盖。`method=None`/`'*'` 表示不校验动词。"""
    target = _segments(ep)
    for verb, b in backend:
        if method is not None and method != '*' and verb != method:
            continue
        cand = _segments(b)
        if len(cand) != len(target):
            continue
        if all(_seg_match(x, y) for x, y in zip(cand, target)):
            return True
    return False


def missing_endpoints(fe_root: pathlib.Path, java_root: pathlib.Path) -> dict[str, set[str]]:
    """真正的缺口：端点 → 未被覆盖的方法集合（任一方法缺 = 该端点入表）。

    方法集合里出现 `'*'` 表示「有自建 fetch 调用方，动词未静态可知」，
    此时只要任一动词被覆盖就放过（避免伪造缺口）。
    """
    calls = frontend_calls(fe_root)
    backend = backend_endpoints(java_root)
    out: dict[str, set[str]] = {}
    for ep, verbs in calls.items():
        concrete = {v for v in verbs if v != '*'}
        unknown = '*' in verbs
        if concrete:
            missing = {v for v in concrete if not covered(ep, backend, v)}
        else:
            missing = set()
        if not missing and unknown and not covered(ep, backend):
            missing = {'*'}
        if missing:
            out[ep] = missing
    return out


def referencing_files(ep: str, fe_root: pathlib.Path) -> set[str]:
    """一个端点被哪些前端文件引用（供报告展示调用方）。"""
    return frontend_calls(fe_root).get(ep, {}).get('*', set()) | {
        f for verbs in frontend_calls(fe_root).get(ep, {}).values() for f in verbs
    }
