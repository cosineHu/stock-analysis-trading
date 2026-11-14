package com.cosine.stock.domain.factor;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.DoubleBinaryOperator;
import java.util.function.DoubleUnaryOperator;

/**
 * 因子公式 DSL 编译器（票 M4-05，TSP dsl.py 逐段移植，baseline e9359c4fa77e）。
 *
 * <p>流水线：text → tokenizer → 递归下降 AST → 语义检查 → 求值计划
 * （{@link FactorExpression}）。编译失败返回结构化错误（E001–E016），永不抛异常。
 *
 * <p><b>算子表</b>（逐条对齐 dsl.py OPERATORS）：
 * 时序族 ts_mean/std/sum/max/min/delay/delta/rank/zscore/corr/cov/quantile/decay_linear；
 * 截面族 rank/zscore/winsorize；算术族 power/clamp/if_else/min/max/log/abs/sign/sqrt。
 *
 * <p><b>窗口纪律</b>（编译期杜绝 Polars 嵌套窗口静默全 null / 未来函数）：
 * ts_delay/ts_delta 负 shift 编译期 E005；截面算子嵌在时序窗口内编译期 E009；
 * 全部滚动窗口 min_samples = n（窗口不满即 null）。
 *
 * <p><b>求值语义</b>（以 dsl.py 生成 Polars Expr 的行为为准，golden 对拍锁定）：
 * NaN≡null；滚动窗口含 NaN → NaN；除法为安全除（分母 0/null → null）；
 * if_else 条件 null → else 分支（Polars when-null 落 otherwise）；and/or 为
 * Kleene 逻辑（false∧null=false、true∨null=true）；截面 rank = 平均秩/非空数；
 * min/max 横向跳过 null（全 null 才 null）；log/sqrt 定义域守卫出 null。
 *
 * <p><b>与上游的有意偏差</b>（port-trace 登记）：① {@code winsorize(x)} 省略 k
 * 在 TSP 实为 IndexError（L322 未先判长度，与「k 可省略, 默认 3」注释相悖）——
 * 本实现按注释意图给默认 k=3；② 嵌套截面（rank(rank(ts_sum))）TSP 因
 * with_columns 批量求值临时列而未捕获 ColumnNotFoundError——本实现显式嵌套
 * 求值天然支持；③ TSP 两阶段「临时列物化」在 Java 为直接嵌套求值（语义等价）。
 */
public final class FactorDsl {

    /** 基准列集合（dsl.py BASE_COLUMNS §3.1；指标列经注册表因子 id 解析）。 */
    public static final Set<String> BASE_COLUMNS = Set.of(
            "open", "high", "low", "close", "volume", "amount",
            "turnover_rate", "prev_close", "raw_close");

    public static final int MAX_AST_DEPTH = 12;
    public static final int MAX_TOKENS = 200;
    public static final int WINDOW_MIN = 2;
    public static final int WINDOW_MAX = 512;
    public static final int DELAY_MAX = 512;
    public static final double POWER_ABS_MAX = 4.0;
    public static final double WINSORIZE_K_MIN = 1.0;
    public static final double WINSORIZE_K_MAX = 6.0;

    /** 算子签名：表达式参数个数 + 常量参数名（常量必须是数字字面量，E003）。 */
    public record OperatorSpec(int exprArity, List<String> constNames, boolean optionalTail) {
    }

    /** 算子表（名 → 签名；定义序 = dsl.py OPERATORS）。 */
    public static final Map<String, OperatorSpec> OPERATORS = buildOperators();

    public static final Set<String> TS_OPERATORS = Set.of(
            "ts_mean", "ts_std", "ts_sum", "ts_max", "ts_min", "ts_delay", "ts_delta",
            "ts_rank", "ts_zscore", "ts_corr", "ts_cov", "ts_quantile", "decay_linear");
    public static final Set<String> CROSS_OPERATORS = Set.of("rank", "zscore", "winsorize");

    private static final Set<String> KEYWORDS = Set.of("and", "or", "not");
    private static final Set<String> CMP_OPS = Set.of(">", ">=", "<", "<=", "==", "!=");
    private static final String UNKNOWN_IDENT = "E001";
    private static final String UNKNOWN_FUNCTION = "E002";

    private FactorDsl() {
    }

    private static Map<String, OperatorSpec> buildOperators() {
        Map<String, OperatorSpec> m = new LinkedHashMap<>();
        m.put("ts_mean", new OperatorSpec(1, List.of("n"), false));
        m.put("ts_std", new OperatorSpec(1, List.of("n"), false));
        m.put("ts_sum", new OperatorSpec(1, List.of("n"), false));
        m.put("ts_max", new OperatorSpec(1, List.of("n"), false));
        m.put("ts_min", new OperatorSpec(1, List.of("n"), false));
        m.put("ts_delay", new OperatorSpec(1, List.of("n"), false));
        m.put("ts_delta", new OperatorSpec(1, List.of("n"), false));
        m.put("ts_rank", new OperatorSpec(1, List.of("n"), false));
        m.put("ts_zscore", new OperatorSpec(1, List.of("n"), false));
        m.put("ts_corr", new OperatorSpec(2, List.of("n"), false));
        m.put("ts_cov", new OperatorSpec(2, List.of("n"), false));
        m.put("ts_quantile", new OperatorSpec(1, List.of("n", "q"), false));
        m.put("decay_linear", new OperatorSpec(1, List.of("n"), false));
        m.put("rank", new OperatorSpec(1, List.of(), false));
        m.put("zscore", new OperatorSpec(1, List.of(), false));
        m.put("winsorize", new OperatorSpec(1, List.of("k"), true));   // k 可省略, 默认 3
        m.put("power", new OperatorSpec(1, List.of("c"), false));
        m.put("clamp", new OperatorSpec(1, List.of("lo", "hi"), false));
        m.put("if_else", new OperatorSpec(3, List.of(), false));
        m.put("min", new OperatorSpec(2, List.of(), false));
        m.put("max", new OperatorSpec(2, List.of(), false));
        m.put("log", new OperatorSpec(1, List.of(), false));
        m.put("abs", new OperatorSpec(1, List.of(), false));
        m.put("sign", new OperatorSpec(1, List.of(), false));
        m.put("sqrt", new OperatorSpec(1, List.of(), false));
        return Map.copyOf(m);
    }

    // ---------------------------------------------------------------- 编译入口

    /**
     * 编译公式文本（用户面）；永不抛异常，失败以 errors 表达（fail-closed）。
     * 标识符宇宙 = 基准列 + 注册因子 id（TSP 同语义：ma5 等未注册指标列
     * 引用 E001，须经注册因子间接表达）。
     */
    public static CompiledFormula compile(String text, FactorRegistry registry) {
        return compile(text, registry, Set.of());
    }

    /**
     * 编译公式文本（内部面）：{@code extraColumns} 扩充标识符宇宙（注册表内置
     * virtual 表达式直接引用面板物理列——TSP scoring_value_expr 在面板列上直接
     * 构造 Polars Expr，无标识符校验；本仓以 DSL 表达式承载时经此参数对齐）。
     * 用户面 validate 不走此路径，错误面与 TSP 完全一致。
     */
    static CompiledFormula compile(String text, FactorRegistry registry, Set<String> extraColumns) {
        if (text == null || text.isBlank()) {
            return failure(text, List.of(FactorDslError.of("E014", "语法错误: 表达式为空", 0)));
        }

        TokenizeResult tokenized = tokenize(text);
        List<FactorDslError> errors = new ArrayList<>();
        if (tokenized.error != null) {
            errors.add(tokenized.error);
        }
        if (tokenized.tokens != null && tokenized.tokens.size() > MAX_TOKENS) {
            errors.add(FactorDslError.of("E007",
                    "规模超限: token 数 " + tokenized.tokens.size() + " > " + MAX_TOKENS, 0));
        }
        if (!errors.isEmpty()) {
            return failure(text, errors);
        }

        ParseResult parsed = new Parser(tokenized.tokens, text).parse();
        if (parsed.error != null) {
            return failure(text, List.of(parsed.error));
        }
        Node ast = parsed.node;

        int depth = astDepth(ast);
        if (depth > MAX_AST_DEPTH) {
            errors.add(FactorDslError.of("E006",
                    "嵌套深度超限: AST 深度 " + depth + " > " + MAX_AST_DEPTH, 0));
        }

        Set<String> identifiers = new TreeSet<>();
        collectIdentifiers(ast, identifiers);
        if (identifiers.isEmpty()) {
            errors.add(FactorDslError.of("E016", "常量表达式: 公式必须引用至少一个数据列或因子", 0));
        }
        for (String name : identifiers) {
            if (!BASE_COLUMNS.contains(name) && registry.get(name) == null
                    && !extraColumns.contains(name)) {
                errors.add(FactorDslError.of(UNKNOWN_IDENT, "未知标识符: " + name, 0,
                        Map.of("name", name)));
            }
        }

        IdentityHashMap<Node, Map<String, Double>> constantsByCall = new IdentityHashMap<>();
        semanticWalk(ast, errors, constantsByCall);

        // 依赖 / 引用因子 / 预热 / 截面标记
        Set<String> dependencies = new TreeSet<>();
        Set<String> referencedFactors = new TreeSet<>();
        for (String name : identifiers) {
            if (BASE_COLUMNS.contains(name) || extraColumns.contains(name)) {
                dependencies.add(name);
                continue;
            }
            FactorSpec spec = registry.get(name);
            if (spec == null) {
                continue;
            }
            referencedFactors.add(name);
            dependencies.addAll(registry.dependenciesOf(name));
        }
        // 逐列累计额外窗口（dsl.py collect_windows 对偶）：沿时序算子路径把 n 加到
        // 该列已累计的根数上；同一列在多路径出现取最大。供 FactorSpec.inputWindows
        // 登记——派生因子的真实预热是「子输入预热 + 本层额外根数」，不是声明值取 max。
        Map<String, Integer> inputWindows = new TreeMap<>();
        collectInputWindows(ast, 0, inputWindows, constantsByCall);
        // 预热 = 沿依赖链累计（dsl.py v0.3.35 新口径：max(factor_warmup_bars(name)
        // + bars)——嵌套窗口累加，引用因子取其链式预热而非声明值。旧「取 max 声明
        // 值 + n+1」会把 ts_mean(ts_sum(close,5),3) 报成 6（正确 9）、
        // close+ma20_bias 报成 1（正确 20））。
        int warmup = 1;
        for (Map.Entry<String, Integer> e : inputWindows.entrySet()) {
            warmup = Math.max(warmup, registry.warmupBarsOf(e.getKey()) + e.getValue());
        }
        boolean crossSectional = containsCross(ast);

        if (!errors.isEmpty()) {
            return new CompiledFormula(false, List.copyOf(errors), dependencies,
                    referencedFactors, warmup, crossSectional, text, null, inputWindows);
        }

        // 阶段一: 校验并拒绝「截面算子嵌在时序窗口内」（Polars 无法单层 over 表达）
        rejectCrossInTs(ast, errors);
        if (!errors.isEmpty()) {
            return new CompiledFormula(false, List.copyOf(errors), dependencies,
                    referencedFactors, warmup, crossSectional, text, null, inputWindows);
        }

        // 阶段二/三: 编译求值计划（Java 显式嵌套求值，无需临时列物化）
        FactorExpression compiled = compileNode(ast, constantsByCall);
        if (compiled == null) {
            errors.add(FactorDslError.of("E009", "产出类型非法: 无法编译为数值表达式", 0));
            return new CompiledFormula(false, List.copyOf(errors), dependencies,
                    referencedFactors, warmup, crossSectional, text, null, inputWindows);
        }
        Set<String> required = new TreeSet<>(dependencies);
        required.addAll(referencedFactors);
        Set<String> requiredColumns = Set.copyOf(required);
        List<FactorDslError> noErrors = List.of();
        FactorExpression guarded = matrix -> {
            for (String column : requiredColumns) {
                if (!matrix.hasColumn(column)) {
                    return null;    // E013 fail-closed（dsl.py frame_transform 缺列 None）
                }
            }
            double[] values = compiled.eval(matrix);
            return values == null ? null : values.clone();
        };
        return new CompiledFormula(true, noErrors, dependencies, referencedFactors,
                warmup, crossSectional, text, guarded, inputWindows);
    }

    private static CompiledFormula failure(String text, List<FactorDslError> errors) {
        return new CompiledFormula(false, errors, Set.of(), Set.of(), 1, false,
                text == null ? "" : text, null, Map.of());
    }

    /**
     * 逐列累计额外窗口（dsl.py {@code collect_windows} 对偶）。
     *
     * <p>沿语法树下钻：叶列记录当前累计根数（同一列多路径取最大）；遇到时序算子
     * 且其常量 {@code n} 在合法范围时，把 n 累加到子树内所有列的根数上。截面算子
     * （rank/zscore/winsorize）与普通算术不改变根数。
     */
    private static void collectInputWindows(Node node, int bars, Map<String, Integer> windows,
                                            IdentityHashMap<Node, Map<String, Double>> constantsByCall) {
        if (node.kind() == Node.Kind.COL) {
            windows.merge(node.value(), bars, Math::max);
        }
        int next = bars;
        if (node.kind() == Node.Kind.CALL && TS_OPERATORS.contains(node.value())) {
            Double n = constantsByCall.getOrDefault(node, Map.of()).get("n");
            if (n != null && n >= 0 && n <= Math.max(WINDOW_MAX, DELAY_MAX)) {
                next = bars + n.intValue();
            }
        }
        for (Node child : node.children()) {
            collectInputWindows(child, next, windows, constantsByCall);
        }
    }

    // ---------------------------------------------------------------- tokenizer

    private enum TokenType { NUM, IDENT, OP }

    private record Token(TokenType type, String text, double num, int offset) {
    }

    private record TokenizeResult(List<Token> tokens, FactorDslError error) {
    }

    /**
     * 扫描器（对齐 dsl.py _TOKEN_RE：数字 {@code \d+(\.\d+)?}、标识符
     * {@code [A-Za-z_][A-Za-z0-9_]*}、双字符比较符优先的运算符集）。
     */
    private static TokenizeResult tokenize(String text) {
        List<Token> tokens = new ArrayList<>();
        int pos = 0;
        int length = text.length();
        while (pos < length) {
            int scanStart = pos;   // 错误偏移 = 匹配起点（\s* 前导空白之前的 pos，Python regex 语义）
            char c = text.charAt(pos);
            while (pos < length && Character.isWhitespace(text.charAt(pos))) {
                pos++;
            }
            if (pos >= length) {
                break;   // 尾部空白
            }
            c = text.charAt(pos);
            if (isDigit(c)) {
                int start = pos;
                while (pos < length && isDigit(text.charAt(pos))) {
                    pos++;
                }
                if (pos < length && text.charAt(pos) == '.' && pos + 1 < length && isDigit(text.charAt(pos + 1))) {
                    pos++;
                    while (pos < length && isDigit(text.charAt(pos))) {
                        pos++;
                    }
                }
                String literal = text.substring(start, pos);
                tokens.add(new Token(TokenType.NUM, literal, Double.parseDouble(literal), start));
                continue;
            }
            if (isIdentStart(c)) {
                int start = pos;
                while (pos < length && isIdentPart(text.charAt(pos))) {
                    pos++;
                }
                tokens.add(new Token(TokenType.IDENT, text.substring(start, pos), 0, start));
                continue;
            }
            if (pos + 1 < length) {
                String two = text.substring(pos, pos + 2);
                if (two.equals(">=") || two.equals("<=") || two.equals("==") || two.equals("!=")) {
                    tokens.add(new Token(TokenType.OP, two, 0, pos));
                    pos += 2;
                    continue;
                }
            }
            if ("+-*/><(),".indexOf(c) >= 0) {
                tokens.add(new Token(TokenType.OP, String.valueOf(c), 0, pos));
                pos++;
                continue;
            }
            return new TokenizeResult(null, FactorDslError.of("E014",
                    "语法错误: 无法识别的字符 '" + c + "'", scanStart));
        }
        return new TokenizeResult(List.copyOf(tokens), null);
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static boolean isIdentStart(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || c == '_';
    }

    private static boolean isIdentPart(char c) {
        return isIdentStart(c) || isDigit(c);
    }

    // ------------------------------------------------------------------- parser

    /** AST 节点（不可变；kind ∈ num/col/unary/bin/call）。 */
    record Node(Kind kind, String value, double num, List<Node> children, int offset) {

        enum Kind { NUM, COL, UNARY, BIN, CALL }
    }

    private record ParseResult(Node node, FactorDslError error) {
    }

    /** 递归下降（优先级 or < and < 比较 < 加减 < 乘除 < 一元负 < 初等）。 */
    private static final class Parser {
        private final List<Token> tokens;
        private final String text;
        private int index;

        Parser(List<Token> tokens, String text) {
            this.tokens = tokens;
            this.text = text;
        }

        ParseResult parse() {
            if (tokens.isEmpty()) {
                return new ParseResult(null, FactorDslError.of("E014", "语法错误: 表达式为空", 0));
            }
            ParseResult result = orExpr();
            if (result.error != null) {
                return result;
            }
            Token rest = peek();
            if (rest != null) {
                return new ParseResult(null, FactorDslError.of("E014",
                        "语法错误: 多余的记号 '" + rest.text + "'", rest.offset));
            }
            return result;
        }

        private Token peek() {
            return index < tokens.size() ? tokens.get(index) : null;
        }

        private Token next() {
            return tokens.get(index++);
        }

        private ParseResult orExpr() {
            ParseResult left = andExpr();
            if (left.error != null) {
                return left;
            }
            Token token;
            while ((token = peek()) != null && token.type == TokenType.IDENT && token.text.equals("or")) {
                next();
                ParseResult right = andExpr();
                if (right.error != null) {
                    return right;
                }
                left = new ParseResult(new Node(Node.Kind.BIN, "or",
                        0, List.of(left.node, right.node), token.offset), null);
            }
            return left;
        }

        private ParseResult andExpr() {
            ParseResult left = cmpExpr();
            if (left.error != null) {
                return left;
            }
            Token token;
            while ((token = peek()) != null && token.type == TokenType.IDENT && token.text.equals("and")) {
                next();
                ParseResult right = cmpExpr();
                if (right.error != null) {
                    return right;
                }
                left = new ParseResult(new Node(Node.Kind.BIN, "and",
                        0, List.of(left.node, right.node), token.offset), null);
            }
            return left;
        }

        private ParseResult cmpExpr() {
            ParseResult left = addExpr();
            if (left.error != null) {
                return left;
            }
            Token token;
            while ((token = peek()) != null && token.type == TokenType.OP && CMP_OPS.contains(token.text)) {
                next();
                ParseResult right = addExpr();
                if (right.error != null) {
                    return right;
                }
                left = new ParseResult(new Node(Node.Kind.BIN, token.text,
                        0, List.of(left.node, right.node), token.offset), null);
            }
            return left;
        }

        private ParseResult addExpr() {
            ParseResult left = mulExpr();
            if (left.error != null) {
                return left;
            }
            Token token;
            while ((token = peek()) != null && token.type == TokenType.OP
                    && (token.text.equals("+") || token.text.equals("-"))) {
                next();
                ParseResult right = mulExpr();
                if (right.error != null) {
                    return right;
                }
                left = new ParseResult(new Node(Node.Kind.BIN, token.text,
                        0, List.of(left.node, right.node), token.offset), null);
            }
            return left;
        }

        private ParseResult mulExpr() {
            ParseResult left = unary();
            if (left.error != null) {
                return left;
            }
            Token token;
            while ((token = peek()) != null && token.type == TokenType.OP
                    && (token.text.equals("*") || token.text.equals("/"))) {
                next();
                ParseResult right = unary();
                if (right.error != null) {
                    return right;
                }
                left = new ParseResult(new Node(Node.Kind.BIN, token.text,
                        0, List.of(left.node, right.node), token.offset), null);
            }
            return left;
        }

        private ParseResult unary() {
            Token token = peek();
            if (token != null && token.type == TokenType.OP && token.text.equals("-")) {
                next();
                ParseResult operand = unary();
                if (operand.error != null) {
                    return operand;
                }
                return new ParseResult(new Node(Node.Kind.UNARY, "-",
                        0, List.of(operand.node), token.offset), null);
            }
            return primary();
        }

        private ParseResult primary() {
            Token token = peek();
            if (token == null) {
                return new ParseResult(null,
                        FactorDslError.of("E014", "语法错误: 表达式意外结束", text.length()));
            }
            Token current = next();
            if (current.type == TokenType.NUM) {
                return new ParseResult(new Node(Node.Kind.NUM, current.text,
                        current.num, List.of(), current.offset), null);
            }
            if (current.type == TokenType.IDENT) {
                if (KEYWORDS.contains(current.text)) {
                    return new ParseResult(null, FactorDslError.of("E014",
                            "语法错误: 关键字 '" + current.text + "' 不能作为操作数", current.offset));
                }
                Token nxt = peek();
                if (nxt != null && nxt.type == TokenType.OP && nxt.text.equals("(")) {
                    return call(current.text, current.offset);
                }
                return new ParseResult(new Node(Node.Kind.COL, current.text,
                        0, List.of(), current.offset), null);
            }
            if (current.text.equals("(")) {
                ParseResult inner = orExpr();
                if (inner.error != null) {
                    return inner;
                }
                Token closing = peek();
                if (closing == null || closing.type != TokenType.OP || !closing.text.equals(")")) {
                    return new ParseResult(null,
                            FactorDslError.of("E014", "语法错误: 缺少右括号 ')'", current.offset));
                }
                next();
                return inner;
            }
            return new ParseResult(null, FactorDslError.of("E014",
                    "语法错误: 意外的记号 '" + current.text + "'", current.offset));
        }

        private ParseResult call(String name, int offset) {
            next();   // consume '('
            List<Node> args = new ArrayList<>();
            Token token = peek();
            if (!(token != null && token.type == TokenType.OP && token.text.equals(")"))) {
                while (true) {
                    ParseResult arg = orExpr();
                    if (arg.error != null) {
                        return arg;
                    }
                    args.add(arg.node);
                    Token separator = peek();
                    if (separator != null && separator.type == TokenType.OP && separator.text.equals(",")) {
                        next();
                        continue;
                    }
                    break;
                }
            }
            Token closing = peek();
            if (closing == null || closing.type != TokenType.OP || !closing.text.equals(")")) {
                return new ParseResult(null, FactorDslError.of("E014",
                        "语法错误: 函数 '" + name + "' 缺少右括号", offset));
            }
            next();
            return new ParseResult(new Node(Node.Kind.CALL, name,
                    0, List.copyOf(args), offset), null);
        }
    }

    // ---------------------------------------------------------- semantic checks

    private static int astDepth(Node node) {
        if (node.children().isEmpty()) {
            return 1;
        }
        int max = 0;
        for (Node child : node.children()) {
            max = Math.max(max, astDepth(child));
        }
        return 1 + max;
    }

    private static void collectIdentifiers(Node node, Set<String> found) {
        if (node.kind() == Node.Kind.COL) {
            found.add(node.value());
        }
        for (Node child : node.children()) {
            collectIdentifiers(child, found);
        }
    }

    private static boolean containsCross(Node node) {
        if (node.kind() == Node.Kind.CALL && CROSS_OPERATORS.contains(node.value())) {
            return true;
        }
        for (Node child : node.children()) {
            if (containsCross(child)) {
                return true;
            }
        }
        return false;
    }

    /** 常量字面量（num 或 -num）取值；非字面量 → null。 */
    private static Double constValue(Node node) {
        if (node.kind() == Node.Kind.NUM) {
            return node.num();
        }
        if (node.kind() == Node.Kind.UNARY && node.children().get(0).kind() == Node.Kind.NUM) {
            return -node.children().get(0).num();
        }
        return null;
    }

    /**
     * 检查函数签名与常量参数范围（对齐 dsl.py _check_call）；返回解析出的常量表。
     * winsorize 尾参 k 可省略（上游缺长度守卫实为 IndexError，此处按注释意图处理）。
     */
    private static Map<String, Double> checkCall(Node node, List<FactorDslError> errors) {
        String name = node.value();
        List<Node> args = node.children();
        OperatorSpec spec = OPERATORS.get(name);
        if (spec == null) {
            errors.add(FactorDslError.of(UNKNOWN_FUNCTION, "未知函数: " + name, node.offset(),
                    Map.of("name", name)));
            return Map.of();
        }
        int exprArity = spec.exprArity();
        List<String> constNames = spec.constNames();
        int totalMin = exprArity + (spec.optionalTail() ? 0 : constNames.size());
        int totalMax = exprArity + constNames.size();
        if (args.size() < totalMin || args.size() > totalMax) {
            errors.add(FactorDslError.of("E003", "函数 " + name + " 参数数量不符: 期望 "
                    + totalMin + "~" + totalMax + " 个, 实际 " + args.size(), node.offset(),
                    Map.of("name", name, "args", args.size())));
            return Map.of();
        }
        Map<String, Double> constants = new LinkedHashMap<>();
        for (int i = 0; i < constNames.size(); i++) {
            String constName = constNames.get(i);
            if (exprArity + i >= args.size()) {
                continue;   // 可选尾参省略（winsorize k → 编译期默认 3）
            }
            Node arg = args.get(exprArity + i);
            Double value = constValue(arg);
            if (value == null) {
                errors.add(FactorDslError.of("E003",
                        "函数 " + name + " 的参数 " + constName + " 必须是数字常量", arg.offset(),
                        Map.of("name", name, "param", constName)));
                continue;
            }
            constants.put(constName, value);
        }
        Double n = constants.get("n");
        if (n != null) {
            if (n != Math.rint(n)) {
                errors.add(FactorDslError.of("E004", "窗口参数必须是整数", node.offset(),
                        Map.of("n", n)));
            } else {
                int nInt = n.intValue();
                if (nInt < 0 && (name.equals("ts_delay") || name.equals("ts_delta"))) {
                    errors.add(FactorDslError.of("E005",
                            "负 shift: " + name + " 的 n 必须 ≥ 0 (负数即未来函数)", node.offset(),
                            Map.of("n", nInt)));
                } else if (name.equals("ts_delay") && (nInt < 1 || nInt > DELAY_MAX)) {
                    errors.add(FactorDslError.of("E004",
                            "ts_delay 的 n 必须在 [1," + DELAY_MAX + "] 内", node.offset(),
                            Map.of("n", nInt)));
                } else if (name.equals("ts_delta") && (nInt < 0 || nInt > DELAY_MAX)) {
                    errors.add(FactorDslError.of("E004",
                            "ts_delta 的 n 必须在 [0," + DELAY_MAX + "] 内", node.offset(),
                            Map.of("n", nInt)));
                } else if (!name.equals("ts_delay") && !name.equals("ts_delta")
                        && (nInt < WINDOW_MIN || nInt > WINDOW_MAX)) {
                    errors.add(FactorDslError.of("E004",
                            "窗口 n 必须在 [" + WINDOW_MIN + "," + WINDOW_MAX + "] 内", node.offset(),
                            Map.of("n", nInt)));
                }
            }
        }
        Double q = constants.get("q");
        if (q != null && !(q > 0.0 && q < 1.0)) {
            errors.add(FactorDslError.of("E004", "ts_quantile 的 q 必须在 (0,1) 开区间内",
                    node.offset(), Map.of("q", q)));
        }
        Double c = constants.get("c");
        if (c != null && Math.abs(c) > POWER_ABS_MAX) {
            errors.add(FactorDslError.of("E010", "power 指数 |c| ≤ " + POWER_ABS_MAX,
                    node.offset(), Map.of("c", c)));
        }
        Double k = constants.get("k");
        if (k != null && (k < WINSORIZE_K_MIN || k > WINSORIZE_K_MAX)) {
            errors.add(FactorDslError.of("E011", "winsorize 的 k 必须在 [1,6] 内",
                    node.offset(), Map.of("k", k)));
        }
        Double lo = constants.get("lo");
        Double hi = constants.get("hi");
        if (lo != null && hi != null && lo > hi) {
            errors.add(FactorDslError.of("E003", "clamp 的 lo 不能大于 hi", node.offset()));
        }
        return constants;
    }

    private static void semanticWalk(Node node, List<FactorDslError> errors,
                                     IdentityHashMap<Node, Map<String, Double>> constantsByCall) {
        if (node.kind() == Node.Kind.CALL) {
            constantsByCall.put(node, checkCall(node, errors));
            for (Node child : node.children()) {
                semanticWalk(child, errors, constantsByCall);
            }
            return;
        }
        if (node.kind() == Node.Kind.BIN && node.value().equals("/")) {
            Node right = node.children().get(1);
            Double denominator = constValue(right);
            if (denominator != null && denominator == 0.0) {
                errors.add(FactorDslError.of("E008", "静态除零: 分母为常量 0", right.offset()));
            }
        }
        for (Node child : node.children()) {
            semanticWalk(child, errors, constantsByCall);
        }
    }

    private static void rejectCrossInTs(Node node, List<FactorDslError> errors) {
        if (node.kind() == Node.Kind.CALL && TS_OPERATORS.contains(node.value())) {
            for (Node child : node.children()) {
                if (containsCross(child)) {
                    errors.add(FactorDslError.of("E009",
                            "截面算子不能嵌在时序窗口内: " + node.value()
                                    + "(...) 的参数含 rank/zscore/winsorize", node.offset()));
                    return;
                }
            }
        }
        for (Node child : node.children()) {
            rejectCrossInTs(child, errors);
        }
    }

    // ------------------------------------------------------------- code generation

    /** 编译 AST 为求值计划（null = 产出类型非法）。 */
    private static FactorExpression compileNode(Node node,
                                                IdentityHashMap<Node, Map<String, Double>> constantsByCall) {
        switch (node.kind()) {
            case NUM: {
                double value = node.num();
                return matrix -> fill(matrix.rowCount(), value);
            }
            case COL: {
                String name = node.value();
                return matrix -> {
                    double[] column = matrix.columnRaw(name);
                    return column == null ? null : column.clone();
                };
            }
            case UNARY: {
                FactorExpression operand = compileNode(node.children().get(0), constantsByCall);
                if (operand == null) {
                    return null;
                }
                return matrix -> {
                    double[] values = operand.eval(matrix);
                    return values == null ? null : negate(values);
                };
            }
            case BIN: {
                String op = node.value();
                FactorExpression left = compileNode(node.children().get(0), constantsByCall);
                FactorExpression right = compileNode(node.children().get(1), constantsByCall);
                if (left == null || right == null) {
                    return null;
                }
                return switch (op) {
                    case "+" -> evalBoth(left, right, FactorOps::add);
                    case "-" -> evalBoth(left, right, FactorOps::subtract);
                    case "*" -> evalBoth(left, right, FactorOps::multiply);
                    case "/" -> evalBoth(left, right, FactorOps::safeDiv);
                    case ">", ">=", "<", "<=", "==", "!=" ->
                            evalBoth(left, right, compare(op));
                    case "and" -> evalBoth(left, right, FactorOps::kleeneAnd);
                    case "or" -> evalBoth(left, right, FactorOps::kleeneOr);
                    default -> null;
                };
            }
            case CALL: {
                return compileCall(node, constantsByCall);
            }
            default:
                return null;
        }
    }

    private interface ArrayCombiner {
        double[] combine(double[] left, double[] right);
    }

    private static FactorExpression evalBoth(FactorExpression left, FactorExpression right,
                                             ArrayCombiner combiner) {
        return matrix -> {
            double[] a = left.eval(matrix);
            double[] b = right.eval(matrix);
            return a == null || b == null ? null : combiner.combine(a, b);
        };
    }

    private static ArrayCombiner compare(String op) {
        return switch (op) {
            case ">" -> FactorOps::greater;
            case ">=" -> FactorOps::greaterEq;
            case "<" -> FactorOps::less;
            case "<=" -> FactorOps::lessEq;
            case "==" -> FactorOps::eq;
            case "!=" -> FactorOps::neq;
            default -> throw new AssertionError(op);
        };
    }

    private static FactorExpression compileCall(Node node,
                                                IdentityHashMap<Node, Map<String, Double>> constantsByCall) {
        String name = node.value();
        List<Node> children = node.children();
        Map<String, Double> constants =
                constantsByCall.getOrDefault(node, Map.of());

        if (TS_OPERATORS.contains(name)) {
            FactorExpression inner = compileNode(children.get(0), constantsByCall);
            if (inner == null) {
                return null;
            }
            if (name.equals("ts_corr") || name.equals("ts_cov")) {
                FactorExpression second = compileNode(children.get(1), constantsByCall);
                if (second == null) {
                    return null;
                }
                int n = intConstant(constants, "n");
                boolean corr = name.equals("ts_corr");
                return matrix -> {
                    double[] a = inner.eval(matrix);
                    double[] b = second.eval(matrix);
                    return a == null || b == null ? null
                            : FactorOps.rollingCorrCov(a, b, corr, n, matrix);
                };
            }
            int n = intConstant(constants, "n");
            Double q = constants.get("q");
            return matrix -> {
                double[] values = inner.eval(matrix);
                return values == null ? null
                        : FactorOps.rollingApply(values, name, n, q, matrix);
            };
        }

        if (CROSS_OPERATORS.contains(name)) {
            FactorExpression inner = compileNode(children.get(0), constantsByCall);
            if (inner == null) {
                return null;
            }
            double k = constants.containsKey("k") ? constants.get("k") : 3.0;
            return switch (name) {
                case "rank" -> (FactorExpression) matrix -> {
                    double[] values = inner.eval(matrix);
                    return values == null ? null : FactorOps.crossRank(values, matrix);
                };
                case "zscore" -> (FactorExpression) matrix -> {
                    double[] values = inner.eval(matrix);
                    return values == null ? null : FactorOps.crossZscore(values, matrix);
                };
                default -> (FactorExpression) matrix -> {
                    double[] values = inner.eval(matrix);
                    return values == null ? null : FactorOps.crossWinsorize(values, k, matrix);
                };
            };
        }

        if (name.equals("if_else")) {
            FactorExpression cond = compileNode(children.get(0), constantsByCall);
            FactorExpression thenExpr = compileNode(children.get(1), constantsByCall);
            FactorExpression elseExpr = compileNode(children.get(2), constantsByCall);
            if (cond == null || thenExpr == null || elseExpr == null) {
                return null;
            }
            return matrix -> {
                double[] c = cond.eval(matrix);
                double[] a = thenExpr.eval(matrix);
                double[] b = elseExpr.eval(matrix);
                if (c == null || a == null || b == null) {
                    return null;
                }
                double[] out = new double[c.length];
                for (int i = 0; i < c.length; i++) {
                    // Polars when-null 落 otherwise：条件 NaN → else 分支
                    out[i] = Double.isNaN(c[i]) || c[i] == 0 ? b[i] : a[i];
                }
                return out;
            };
        }

        List<FactorExpression> args = new ArrayList<>();
        for (Node child : children) {
            FactorExpression arg = compileNode(child, constantsByCall);
            if (arg == null) {
                return null;
            }
            args.add(arg);
        }
        return switch (name) {
            case "log" -> unaryGuarded(args.get(0), FactorOps::logGuarded);
            case "sqrt" -> unaryGuarded(args.get(0), FactorOps::sqrtGuarded);
            case "abs" -> unaryGuarded(args.get(0), FactorOps::abs);
            case "sign" -> unaryGuarded(args.get(0), FactorOps::sign);
            case "power" -> {
                double c = constants.containsKey("c") ? constants.get("c") : 1.0;
                yield unaryGuarded(args.get(0), value -> Math.pow(value, c));
            }
            case "clamp" -> {
                double lo = constants.get("lo");
                double hi = constants.get("hi");
                yield unaryGuarded(args.get(0), value -> Math.min(Math.max(value, lo), hi));
            }
            case "min" -> evalBoth(args.get(0), args.get(1), FactorOps::horizontalMin);
            case "max" -> evalBoth(args.get(0), args.get(1), FactorOps::horizontalMax);
            default -> null;
        };
    }

    private static FactorExpression unaryGuarded(FactorExpression operand,
                                                 DoubleUnaryOperator fn) {
        return matrix -> {
            double[] values = operand.eval(matrix);
            if (values == null) {
                return null;
            }
            double[] out = new double[values.length];
            for (int i = 0; i < values.length; i++) {
                out[i] = Double.isNaN(values[i]) ? Double.NaN : fn.applyAsDouble(values[i]);
            }
            return out;
        };
    }

    private static int intConstant(Map<String, Double> constants, String key) {
        Double value = constants.get(key);
        return value == null ? 0 : value.intValue();
    }

    private static double[] fill(int rows, double value) {
        double[] out = new double[rows];
        Arrays.fill(out, value);
        return out;
    }

    private static double[] negate(double[] values) {
        double[] out = new double[values.length];
        for (int i = 0; i < values.length; i++) {
            out[i] = -values[i];
        }
        return out;
    }

    // ------------------------------------------------------------------- 求值核

    /**
     * 向量原语（时序滚动 / 截面分组 / 逐元素算术）。NaN≡null；语义以
     * dsl.py 生成 Polars Expr 的行为为准（golden 逐值锁定），静态方法保持无状态。
     */
    static final class FactorOps {

        private FactorOps() {
        }

        static double[] add(double[] a, double[] b) {
            return elementwise(a, b, (x, y) -> x + y);
        }

        static double[] subtract(double[] a, double[] b) {
            return elementwise(a, b, (x, y) -> x - y);
        }

        static double[] multiply(double[] a, double[] b) {
            return elementwise(a, b, (x, y) -> x * y);
        }

        /** 安全除（dsl.py _safe_div：分母 null/0 → null，其余正常除）。 */
        static double[] safeDiv(double[] a, double[] b) {
            double[] out = new double[a.length];
            for (int i = 0; i < a.length; i++) {
                out[i] = Double.isNaN(b[i]) || b[i] == 0 ? Double.NaN : a[i] / b[i];
            }
            return out;
        }

        static double[] greater(double[] a, double[] b) {
            return elementwise(a, b, (x, y) -> x > y ? 1.0 : 0.0);
        }

        static double[] greaterEq(double[] a, double[] b) {
            return elementwise(a, b, (x, y) -> x >= y ? 1.0 : 0.0);
        }

        static double[] less(double[] a, double[] b) {
            return elementwise(a, b, (x, y) -> x < y ? 1.0 : 0.0);
        }

        static double[] lessEq(double[] a, double[] b) {
            return elementwise(a, b, (x, y) -> x <= y ? 1.0 : 0.0);
        }

        static double[] eq(double[] a, double[] b) {
            return elementwise(a, b, (x, y) -> x == y ? 1.0 : 0.0);
        }

        static double[] neq(double[] a, double[] b) {
            return elementwise(a, b, (x, y) -> x != y ? 1.0 : 0.0);
        }

        /** Kleene and（Polars & 语义：false ∧ null = false）。 */
        static double[] kleeneAnd(double[] a, double[] b) {
            double[] out = new double[a.length];
            for (int i = 0; i < a.length; i++) {
                if ((!Double.isNaN(a[i]) && a[i] == 0) || (!Double.isNaN(b[i]) && b[i] == 0)) {
                    out[i] = 0.0;
                } else if (Double.isNaN(a[i]) || Double.isNaN(b[i])) {
                    out[i] = Double.NaN;
                } else {
                    out[i] = 1.0;
                }
            }
            return out;
        }

        /** Kleene or（Polars | 语义：true ∨ null = true）。 */
        static double[] kleeneOr(double[] a, double[] b) {
            double[] out = new double[a.length];
            for (int i = 0; i < a.length; i++) {
                if ((!Double.isNaN(a[i]) && a[i] == 1.0) || (!Double.isNaN(b[i]) && b[i] == 1.0)) {
                    out[i] = 1.0;
                } else if (Double.isNaN(a[i]) || Double.isNaN(b[i])) {
                    out[i] = Double.NaN;
                } else {
                    out[i] = 0.0;
                }
            }
            return out;
        }

        static double[] horizontalMin(double[] a, double[] b) {
            return horizontal(a, b, true);
        }

        static double[] horizontalMax(double[] a, double[] b) {
            return horizontal(a, b, false);
        }

        /** Polars min/max_horizontal：跳过 null，双 null 才 null。 */
        private static double[] horizontal(double[] a, double[] b, boolean min) {
            double[] out = new double[a.length];
            for (int i = 0; i < a.length; i++) {
                boolean aNaN = Double.isNaN(a[i]);
                boolean bNaN = Double.isNaN(b[i]);
                if (aNaN && bNaN) {
                    out[i] = Double.NaN;
                } else if (aNaN) {
                    out[i] = b[i];
                } else if (bNaN) {
                    out[i] = a[i];
                } else {
                    out[i] = min ? Math.min(a[i], b[i]) : Math.max(a[i], b[i]);
                }
            }
            return out;
        }

        static double logGuarded(double value) {
            return value > 0 ? Math.log(value) : Double.NaN;
        }

        static double sqrtGuarded(double value) {
            return value >= 0 ? Math.sqrt(value) : Double.NaN;
        }

        static double abs(double value) {
            return Math.abs(value);
        }

        static double sign(double value) {
            return Math.signum(value);
        }

        private static double[] elementwise(double[] a, double[] b, DoubleBinaryOperator fn) {
            double[] out = new double[a.length];
            for (int i = 0; i < a.length; i++) {
                out[i] = Double.isNaN(a[i]) || Double.isNaN(b[i]) ? Double.NaN : fn.applyAsDouble(a[i], b[i]);
            }
            return out;
        }

        // ------------------------------------------------------------- 时序算子

        /** 时序算子分发（逐 symbol 段滚动；min_samples = n，窗口含 NaN → NaN）。 */
        static double[] rollingApply(double[] values, String op, int n, Double q, FactorMatrix matrix) {
            double[] out = nanOf(values.length);
            for (int s = 0; s < matrix.segmentCount(); s++) {
                int start = matrix.segmentStart(s);
                int end = matrix.segmentEnd(s);
                for (int t = start; t < end; t++) {
                    out[t] = switch (op) {
                        case "ts_mean" -> windowStat(values, start, t, n, FactorOps::meanOf);
                        case "ts_std" -> windowStat(values, start, t, n, FactorOps::stdOf);
                        case "ts_sum" -> windowStat(values, start, t, n, FactorOps::sumOf);
                        case "ts_max" -> windowStat(values, start, t, n, FactorOps::maxOf);
                        case "ts_min" -> windowStat(values, start, t, n, FactorOps::minOf);
                        case "ts_delay" -> t - n >= start ? values[t - n] : Double.NaN;
                        case "ts_delta" -> t - n >= start
                                ? (Double.isNaN(values[t]) || Double.isNaN(values[t - n])
                                ? Double.NaN : values[t] - values[t - n])
                                : Double.NaN;
                        case "ts_rank" -> windowStat(values, start, t, n, FactorOps::rankOfLast);
                        case "ts_quantile" -> windowStat(values, start, t, n,
                                window -> quantileNearest(window, q == null ? 0.5 : q));
                        case "ts_zscore" -> zscoreWindow(values, start, t, n);
                        case "decay_linear" -> decayLinear(values, start, t, n);
                        default -> throw new AssertionError(op);
                    };
                }
            }
            return out;
        }

        /** Pearson 滚动相关/样本协方差（ddof=1，dsl.py rolling_corr/cov 镜像）。 */
        static double[] rollingCorrCov(double[] a, double[] b, boolean corr, int n, FactorMatrix matrix) {
            double[] out = nanOf(a.length);
            for (int s = 0; s < matrix.segmentCount(); s++) {
                int start = matrix.segmentStart(s);
                int end = matrix.segmentEnd(s);
                for (int t = start + n - 1; t < end; t++) {
                    double[] wa = new double[n];
                    double[] wb = new double[n];
                    boolean hasNaN = false;
                    for (int i = 0; i < n; i++) {
                        wa[i] = a[t - n + 1 + i];
                        wb[i] = b[t - n + 1 + i];
                        hasNaN |= Double.isNaN(wa[i]) || Double.isNaN(wb[i]);
                    }
                    if (hasNaN) {
                        continue;   // null → null
                    }
                    double ma = meanOf(wa);
                    double mb = meanOf(wb);
                    double cov = 0;
                    double va = 0;
                    double vb = 0;
                    for (int i = 0; i < n; i++) {
                        cov += (wa[i] - ma) * (wb[i] - mb);
                        va += (wa[i] - ma) * (wa[i] - ma);
                        vb += (wb[i] - mb) * (wb[i] - mb);
                    }
                    cov /= (n - 1);
                    va /= (n - 1);
                    vb /= (n - 1);
                    if (corr) {
                        double den = Math.sqrt(va) * Math.sqrt(vb);
                        out[t] = den == 0 ? Double.NaN : cov / den;
                    } else {
                        out[t] = cov;
                    }
                }
            }
            return out;
        }

        private interface WindowStat {
            double apply(double[] window);
        }

        /** 窗口统计：前置不足 n → NaN；窗口含 NaN → NaN（Polars min_samples=n）。 */
        private static double windowStat(double[] values, int start, int t, int n, WindowStat stat) {
            if (t - n + 1 < start) {
                return Double.NaN;
            }
            double[] window = new double[n];
            for (int i = 0; i < n; i++) {
                window[i] = values[t - n + 1 + i];
                if (Double.isNaN(window[i])) {
                    return Double.NaN;
                }
            }
            return stat.apply(window);
        }

        static double meanOf(double[] window) {
            double sum = 0;
            for (double v : window) {
                sum += v;
            }
            return sum / window.length;
        }

        static double sumOf(double[] window) {
            double sum = 0;
            for (double v : window) {
                sum += v;
            }
            return sum;
        }

        /** 样本标准差 ddof=1（Polars rolling_std 默认）。 */
        static double stdOf(double[] window) {
            double mean = meanOf(window);
            double sse = 0;
            for (double v : window) {
                sse += (v - mean) * (v - mean);
            }
            return Math.sqrt(sse / (window.length - 1));
        }

        static double maxOf(double[] window) {
            double max = -Double.MAX_VALUE;
            for (double v : window) {
                max = Math.max(max, v);
            }
            return max;
        }

        static double minOf(double[] window) {
            double min = Double.MAX_VALUE;
            for (double v : window) {
                min = Math.min(min, v);
            }
            return min;
        }

        /** 滚动秩：窗口末值在窗内的平均秩（1 基；Polars rolling_rank method=average）。 */
        static double rankOfLast(double[] window) {
            double last = window[window.length - 1];
            int less = 0;
            int ties = 0;
            for (double v : window) {
                if (v < last) {
                    less++;
                } else if (v == last) {
                    ties++;
                }
            }
            return less + (ties + 1) / 2.0;
        }

        /** 滚动分位（Polars nearest 插值 = floor(idx+0.5)，探测锁定）。 */
        static double quantileNearest(double[] window, double q) {
            double[] sorted = window.clone();
            Arrays.sort(sorted);
            double idx = q * (sorted.length - 1);
            int nearest = (int) Math.floor(idx + 0.5);
            return sorted[nearest];
        }

        /** ts_zscore：when(std>0).then((x-mean)/std).otherwise(null)。 */
        private static double zscoreWindow(double[] values, int start, int t, int n) {
            if (t - n + 1 < start) {
                return Double.NaN;
            }
            double[] window = new double[n];
            for (int i = 0; i < n; i++) {
                window[i] = values[t - n + 1 + i];
                if (Double.isNaN(window[i])) {
                    return Double.NaN;
                }
            }
            double std = stdOf(window);
            return std > 0 ? (window[n - 1] - meanOf(window)) / std : Double.NaN;
        }

        /** decay_linear：权重 n..1 / n(n+1)/2（近端权重大；_safe_div 镜像）。 */
        private static double decayLinear(double[] values, int start, int t, int n) {
            if (t - n + 1 < start) {
                return Double.NaN;
            }
            double weighted = 0;
            for (int i = 0; i < n; i++) {
                double v = values[t - i];
                if (Double.isNaN(v)) {
                    return Double.NaN;
                }
                weighted += (n - i) * v;
            }
            double total = n * (n + 1) / 2.0;
            return total == 0 ? Double.NaN : weighted / total;
        }

        // ------------------------------------------------------------- 截面算子

        /** rank = 平均秩 / 非空数（dsl.py rank(method=average).over(date)/count）。 */
        static double[] crossRank(double[] values, FactorMatrix matrix) {
            double[] out = nanOf(values.length);
            for (int g = 0; g < matrix.dateGroupCount(); g++) {
                int[] rows = matrix.dateGroupRows(g);
                int count = 0;
                for (int row : rows) {
                    if (!Double.isNaN(values[row])) {
                        count++;
                    }
                }
                if (count == 0) {
                    continue;
                }
                double[] sorted = new double[count];
                int m = 0;
                for (int row : rows) {
                    if (!Double.isNaN(values[row])) {
                        sorted[m++] = values[row];
                    }
                }
                Arrays.sort(sorted);
                for (int row : rows) {
                    if (Double.isNaN(values[row])) {
                        continue;
                    }
                    int less = 0;
                    int ties = 0;
                    for (double v : sorted) {
                        if (v < values[row]) {
                            less++;
                        } else if (v == values[row]) {
                            ties++;
                        } else {
                            break;
                        }
                    }
                    out[row] = (less + (ties + 1) / 2.0) / count;
                }
            }
            return out;
        }

        /** zscore：when(std>0).then((x-mean)/std).otherwise(null)（ddof=1）。 */
        static double[] crossZscore(double[] values, FactorMatrix matrix) {
            double[] out = nanOf(values.length);
            for (int g = 0; g < matrix.dateGroupCount(); g++) {
                int[] rows = matrix.dateGroupRows(g);
                double mean = 0;
                int count = 0;
                for (int row : rows) {
                    if (!Double.isNaN(values[row])) {
                        mean += values[row];
                        count++;
                    }
                }
                if (count == 0) {
                    continue;
                }
                mean /= count;
                double sse = 0;
                for (int row : rows) {
                    if (!Double.isNaN(values[row])) {
                        sse += (values[row] - mean) * (values[row] - mean);
                    }
                }
                double std = count > 1 ? Math.sqrt(sse / (count - 1)) : Double.NaN;
                for (int row : rows) {
                    if (Double.isNaN(values[row])) {
                        continue;
                    }
                    out[row] = std > 0 ? (values[row] - mean) / std : Double.NaN;
                }
            }
            return out;
        }

        /** winsorize：clip(mean ± k·std)；x null → null；组内非空 &lt; 2 → std null → 不截。 */
        static double[] crossWinsorize(double[] values, double k, FactorMatrix matrix) {
            double[] out = nanOf(values.length);
            for (int g = 0; g < matrix.dateGroupCount(); g++) {
                int[] rows = matrix.dateGroupRows(g);
                double mean = 0;
                int count = 0;
                for (int row : rows) {
                    if (!Double.isNaN(values[row])) {
                        mean += values[row];
                        count++;
                    }
                }
                if (count == 0) {
                    continue;
                }
                mean /= count;
                double sse = 0;
                for (int row : rows) {
                    if (!Double.isNaN(values[row])) {
                        sse += (values[row] - mean) * (values[row] - mean);
                    }
                }
                Double std = count > 1 ? Math.sqrt(sse / (count - 1)) : null;
                Double lo = std == null ? null : mean - k * std;
                Double hi = std == null ? null : mean + k * std;
                for (int row : rows) {
                    if (Double.isNaN(values[row])) {
                        continue;
                    }
                    double v = values[row];
                    if (lo != null && v < lo) {
                        v = lo;
                    }
                    if (hi != null && v > hi) {
                        v = hi;
                    }
                    out[row] = v;
                }
            }
            return out;
        }

        private static double[] nanOf(int length) {
            double[] out = new double[length];
            Arrays.fill(out, Double.NaN);
            return out;
        }
    }
}
