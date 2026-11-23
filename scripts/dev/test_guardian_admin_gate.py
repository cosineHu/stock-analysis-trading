"""`check-guardian-admin-gate.py` 的回归测试（M107）。

跑法：`python -m pytest scripts/dev/test_guardian_admin_gate.py -q`
（CI 的 endpoint-guard job 会跑；不依赖 JDK/Maven，秒级。）

守卫的失效模式与 M106 同族——**工具自洽地错**：抽取器若抽不到方法体（花括号
配平写错、注解形态偏离预期），就会「所有写端点都缺门」或「一条都没抽到」，
而两种情形下的结论都不可信。所以本测试钉的**不是**「真实控制器全绿」
（那是脚本运行结果），而是抽取器与判据在**构造输入**上的绝对行为。
"""
import importlib.util
import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))

# 脚本名带连字符（CI 命令行友好）→ 不能直接 import，按文件路径加载
_SPEC = importlib.util.spec_from_file_location(
    'check_guardian_admin_gate',
    pathlib.Path(__file__).resolve().parent / 'check-guardian-admin-gate.py')
G = importlib.util.module_from_spec(_SPEC)
_SPEC.loader.exec_module(G)


HEADER = '''
@RestController
@RequestMapping("/api/backtest")
public class FakeTspController {
'''

def wrap(body: str) -> str:
    return HEADER + body + '\n}\n'


def test_missing_gate_is_reported():
    text = wrap('''
    /** 写端点没有门。 */
    @PostMapping("/guardian/run")
    public Map<String, Object> runAll() {
        return Map.of("ok", true);
    }
''')
    every, gated, allowed, missing = G.scan(text)
    assert every == ['POST /api/backtest/guardian/run']
    assert gated == []
    assert missing == ['POST /api/backtest/guardian/run']


def test_gate_in_body_is_accepted():
    text = wrap('''
    @PatchMapping("/guardian/config")
    public Map<String, Object> patch() {
        adminGate.requireAdmin();   // 门
        return Map.of();
    }
''')
    every, gated, allowed, missing = G.scan(text)
    assert every == ['PATCH /api/backtest/guardian/config']
    assert gated == every
    assert missing == []


def test_gate_only_in_comment_does_not_count():
    """注释里的门是纸做的——必须剔除注释再判（否则「写个 TODO 就过」）。"""
    text = wrap('''
    @PostMapping("/guardian/run")
    public Map<String, Object> runAll() {
        // TODO: adminGate.requireAdmin() 待补
        /* adminGate.requireAdmin(); */
        return Map.of();
    }
''')
    every, gated, allowed, missing = G.scan(text)
    assert gated == []
    assert missing == ['POST /api/backtest/guardian/run']


def test_gate_in_a_neighbouring_method_does_not_leak():
    """花括号配平：门写在下一个方法里不能给上一个方法「借光」。"""
    text = wrap('''
    @PostMapping("/guardian/{strategyId}/drop")
    public Map<String, Object> drop() {
        return profiles.drop("x");
    }

    @PostMapping("/guardian/{strategyId}/rerun")
    public Map<String, Object> rerun() {
        adminGate.requireAdmin();
        return Map.of();
    }
''')
    every, gated, allowed, missing = G.scan(text)
    assert every == ['POST /api/backtest/guardian/{strategyId}/drop',
                     'POST /api/backtest/guardian/{strategyId}/rerun']
    assert gated == ['POST /api/backtest/guardian/{strategyId}/rerun']
    assert missing == ['POST /api/backtest/guardian/{strategyId}/drop']


def test_read_mappings_are_not_in_scope():
    """GET 不在写面判据里（读面对普通用户开放是 M107 的有意设计）。"""
    text = wrap('''
    @GetMapping("/guardian/overview")
    public Map<String, Object> overview() {
        return Map.of();
    }
''')
    every, _, _, _ = G.scan(text)
    assert every == []


def test_allowlist_requires_non_blank_reason():
    """白名单不是静默豁免：空理由等于没写，仍算缺门。"""
    text = wrap('''
    @PostMapping("/guardian/run")
    public Map<String, Object> runAll() {
        return Map.of();
    }
''')
    key = 'POST /api/backtest/guardian/run'
    saved = dict(G.ALLOW)
    try:
        G.ALLOW[key] = '  '
        assert G.scan(text)[3] == [key]
        G.ALLOW[key] = '挖掘发布旁路是普通用户功能（票09）'
        every, gated, allowed, missing = G.scan(text)
        assert allowed == [key]
        assert missing == []
    finally:
        G.ALLOW.clear()
        G.ALLOW.update(saved)


def test_class_base_path_is_prepended_like_spring():
    """Spring 语义：方法级路径恒追加在类级基路径后，不以 / 开头也不是绝对覆盖。"""
    text = ('@RestController\n@RequestMapping("/api/backtest")\n'
            'public class C {\n'
            '  @PostMapping("guardian/run")\n'      # 无反斜杠形态
            '  public void a() { adminGate.requireAdmin(); }\n'
            '}\n')
    every, gated, missing = G.scan(text)[:3]
    assert every == ['POST /api/backtest/guardian/run']
    assert gated == every
    assert missing == []