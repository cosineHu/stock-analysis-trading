"""`api_surface.py` 的回归测试——把五次历史漏判各锁一条。

跑法：`python -m pytest scripts/dev/test_api_surface.py -q`
（CI 的 endpoint-guard job 会跑；不依赖 JDK/Maven，秒级。）
"""
import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))

import api_surface as S  # noqa: E402


# ── 前端抽取 ────────────────────────────────────────────────────────────

def test_captures_function_call_interpolation():
    """漏判 #1：字符类不含圆括号 → `${encodeURIComponent(id)}` 整条丢失。

    `lib/api.ts` 里这种插值有 100 处，含 /financials/metrics、/ext-data/{}/series
    等大量真实调用面；漏了会把已实现端点报成缺失（或反过来把缺口算少）。
    """
    text = "request(`/api/ext-data/${encodeURIComponent(id)}/series?field=x`)"
    assert S.iter_api_paths(text) == ['ext-data/{}/series']


def test_captures_nested_ternary_interpolation():
    text = "`/api/custom-signals/${encodeURIComponent(id)}/${archived ? 'archive' : 'unarchive'}`"
    assert S.iter_api_paths(text) == ['custom-signals/{}/{}']


def test_query_suffix_interpolation_is_truncated():
    """漏判 #2：``` `/api/alerts${s ? `?${s}` : ''}` ``` 的插值是查询串。

    不截断会造出 `alerts{}` 这种不存在的端点，虚增缺口。
    """
    assert S.iter_api_paths("`/api/alerts${s ? `?${s}` : ''}`") == ['alerts']
    assert S.iter_api_paths("`/api/paper/orders${q ? `?${q}` : ''}`") == ['paper/orders']


def test_ignores_jsx_text_and_comments():
    """漏判 #3：`/api/` 也出现在 JSX 正文与 JSDoc 里，那不是端点。

        <span>/api/openapi.json?tier=a</span>
        * 数据: GET /api/sector-rotation (全量分钟聚合...)
    """
    text = '''
    // 数据: GET /api/sector-rotation (全量分钟聚合)
    /* 契约文档 /api/openapi.json */
    <span className="font-mono">/api/openapi.json?tier=a</span>
    '''
    assert S.iter_api_paths(text) == []


def test_ignores_absolute_hosts():
    """`https://open.bigmodel.cn/api/paas/v4` 是第三方地址，不是本仓端点。"""
    assert S.iter_api_paths("const BASE = 'https://open.bigmodel.cn/api/paas/v4'") == []


def test_keeps_single_quoted_and_plain_strings():
    text = """request('/api/kline/daily', { method: 'POST' })"""
    assert S.iter_api_paths(text) == ['kline/daily']


# ── api.ts 方法块解析 ───────────────────────────────────────────────────

API_TS_SAMPLE = """\
export const api = {
  quoteInterval: () =>
    request<{ interval: number }>('/api/settings/preferences/quote-interval'),

  updateQuoteInterval: (interval: number) =>
    request<{ interval: number }>('/api/settings/preferences/quote-interval', {
      method: 'PUT',
      body: JSON.stringify({ interval }),
    }),

  customSignalsList: () =>
    request<{ signals: unknown[] }>('/api/custom-signals'),

  customSignalSave: (signal: unknown) =>
    request<{ ok: boolean }>('/api/custom-signals', {
      method: 'POST',
      body: JSON.stringify(signal),
    }),
}
"""


def test_block_parsing_handles_multiline_arrow_bodies():
    """漏判 #4：逐行扫描会把路径挂到上一个方法名，全站只认出 30/262。

    路径常写在箭头函数体的下一行，必须按块切。
    """
    methods = S.frontend_api_methods(API_TS_SAMPLE)
    assert methods['settings/preferences/quote-interval'] == {'GET', 'PUT'}
    assert methods['custom-signals'] == {'GET', 'POST'}


def test_methods_are_separated_per_verb():
    """方法必须分开记：GET quote-interval 存在不代表 PUT quote-interval 存在。"""
    methods = S.frontend_api_methods(API_TS_SAMPLE)
    assert 'PUT' in methods['settings/preferences/quote-interval']
    assert 'POST' not in methods['settings/preferences/quote-interval']


def test_api_names_map_back_to_endpoints():
    names = S.frontend_api_names(API_TS_SAMPLE)
    assert names['settings/preferences/quote-interval'] == {'quoteInterval', 'updateQuoteInterval'}
    assert names['custom-signals'] == {'customSignalsList', 'customSignalSave'}


def test_async_generator_method_is_its_own_block():
    """漏判 #6：`async *name(...)` 不被 `^  (\\w+):` 匹配 → 整段并入上一个方法。

    后果是 `async *financialAnalyzeStream` 的 POST 被算成上一个方法
    （financialReportDelete）的第二个动作，报出「DELETE /api/financials/analyze」
    这种根本不存在的端点，同时真端点 `POST /api/financials/analyze` 反而消失。
    """
    text = """\
export const api = {
  financialReportDelete: (id: string) =>
    request<{ ok: boolean }>(`/api/financials/reports/${id}`, { method: 'DELETE' }),

  async *financialAnalyzeStream(symbol: string) {
    const res = await fetch('/api/financials/analyze', { method: 'POST' })
  },
}
"""
    methods = S.frontend_api_methods(text)
    assert 'DELETE' not in methods.get('financials/analyze', set()), \
        'analyze 不该被算成 DELETE'
    assert methods.get('financials/analyze') == {'POST'}
    assert methods.get('financials/reports/{}') == {'DELETE'}


# ── 匹配语义 ────────────────────────────────────────────────────────────

def test_literal_path_segment_is_matched():
    backend = {('GET', 'kline/daily'), ('POST', 'kline/daily')}
    assert S.covered('kline/daily', backend, 'GET')
    assert S.covered('kline/daily', backend, 'POST')
    assert not S.covered('kline/daily', backend, 'PUT')


def test_backend_path_variable_matches_any_segment():
    backend = {('GET', 'custom-signals/{}/archive')}
    assert S.covered('custom-signals/sig_1/archive', backend, 'GET')
    assert S.covered('custom-signals/{}/archive', backend, 'GET')


def test_frontend_interpolation_is_wildcard_but_method_still_checked():
    """前端 `{}` 两侧都当通配，靠方法区分，避免假覆盖。

    `PUT /api/ext-data/{}` 不该被 `GET /api/ext-data/detect-url` 命中。
    """
    backend = {('GET', 'ext-data/detect-url')}
    assert S.covered('ext-data/{}', backend, 'GET')
    assert not S.covered('ext-data/{}', backend, 'PUT')


def test_get_does_not_cover_put_on_same_path():
    """漏判 #5（最贵的一个）：`GET /api/settings/preferences/{name}` 曾把 46 个
    偏好写开关全部判成「已实现」——整族设置项的点开关都是 405/404。"""
    backend = {('GET', 'settings/preferences/{}'), ('GET', 'settings/preferences')}
    assert not S.covered('settings/preferences/quote-interval', backend, 'PUT')
    assert S.covered('settings/preferences', backend, 'GET')


def test_unknown_verb_from_self_built_fetch_is_lenient():
    """自建 fetch 的动词静态不可知 → 任一方法命中即放过（宁可漏报不伪造缺口）。"""
    backend = {('GET', 'task-registry')}
    assert S.covered('task-registry', backend, '*')
    assert S.covered('task-registry', backend)
