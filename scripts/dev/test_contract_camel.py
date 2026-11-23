"""check-contract-camel.py 抽取器行为回归（5 类历史漏判各一条）。

守卫的价值全在「它扫的是文本还是它声称保真的那个事实」。以下每条都对应一种
曾经让守卫或测试变假绿的形态：

1. 只在注释里写的 snake 键不算映射（`@JsonProperty` 出现在注释里 = 没加注解）；
2. 请求体/内部 DTO 不在契约面上 —— 误报会让守卫被关掉；
3. 不可达的 record 不报（否则噪音淹没真信号）；
4. 同名 record 跨模块必须都检（M110 实证：TestResult / ProbeResult 各两份）；
5. 非法 camel 组件必须报，`@JsonProperty` 映射过的必须放过（正反两面都钉）。
"""

import importlib.util
from pathlib import Path

import pytest

SCRIPT = Path(__file__).resolve().parent / 'check-contract-camel.py'


def load():
    spec = importlib.util.spec_from_file_location('check_contract_camel', SCRIPT)
    mod = importlib.util.module_from_spec(spec)
    import sys
    sys.modules['check_contract_camel'] = mod
    spec.loader.exec_module(mod)
    return mod


m = load()


CTRL = '''
@RestController
public class T {
    public SingleResponse<FooVO> get() { return null; }
}
'''


def records_of(src, rel='X.java'):
    return m.parse_records_text(src, rel)


def test_plain_camel_component_is_reported():
    src = CTRL + '''
    record FooVO(Long id, String badKey) { }
    '''
    viol, checked = m.reachable_violations(records_of(src), m.controller_response_types_text(CTRL))
    assert checked == 1
    assert ('FooVO', 'badKey') in {(t, c) for t, c, _ in viol}


def test_jsonproperty_mapped_component_is_accepted():
    src = CTRL + '''
    record FooVO(Long id, @JsonProperty("bad_key") String badKey) { }
    '''
    viol, _ = m.reachable_violations(records_of(src), m.controller_response_types_text(CTRL))
    assert viol == []


def test_annotation_only_in_comment_does_not_count():
    # 注释里出现 @JsonProperty 是「看起来像修过」的典型假绿；strip_comments 后必须失效
    src = CTRL + '''
    // record FooVO(Long id, @JsonProperty("bad_key") String badKey) { }
    record FooVO(Long id, String badKey) { }
    '''
    viol, _ = m.reachable_violations(records_of(src), m.controller_response_types_text(CTRL))
    assert ('FooVO', 'badKey') in {(t, c) for t, c, _ in viol}


def test_unreachable_record_is_not_reported():
    src = CTRL + '''
    record FooVO(Long id) { }
    record InternalDto(String alsoBad) { }
    '''
    viol, _ = m.reachable_violations(records_of(src), m.controller_response_types_text(CTRL))
    assert viol == []


def test_nested_record_type_is_followed():
    src = CTRL + '''
    record FooVO(Long id, NestedVO nested) { }
    record NestedVO(String deepBad) { }
    '''
    viol, checked = m.reachable_violations(records_of(src), m.controller_response_types_text(CTRL))
    assert checked == 2
    assert ('NestedVO', 'deepBad') in {(t, c) for t, c, _ in viol}


def test_same_simple_name_in_two_files_both_checked():
    """同名 record 跨模块真实存在：先见到的那份不得把另一份掩掉。"""
    a = [m.Record('Result', 'A.java', [m.Component('', 'badOne', False)])]
    b = [m.Record('Result', 'B.java', [m.Component('', 'badTwo', False)])]
    viol, checked = m.reachable_violations(a + b, {'Result'})
    assert checked == 2
    assert {c for _, c, _ in viol} == {'badOne', 'badTwo'}


def test_allow_entry_requires_non_blank_reason():
    for key, why in m.ALLOW.items():
        assert key.count('#') == 1, f'豁免键必须写成 Type#component: {key}'
        assert why.strip(), f'豁免 {key} 缺理由'


def test_generic_return_type_argument_is_a_root():
    src = '''
@RestController
public class T {
    public MultiResponse<PoolVO> pool() { return null; }
}
'''
    roots = m.controller_response_types_text(src)
    assert 'PoolVO' in roots