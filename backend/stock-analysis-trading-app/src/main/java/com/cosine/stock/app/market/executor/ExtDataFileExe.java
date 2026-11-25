package com.cosine.stock.app.market.executor;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.util.SafeEcho;
import com.cosine.stock.infrastructure.storage.market.ExtDataStore;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.springframework.stereotype.Component;

/**
 * 扩展数据本地面（撤 EXTDATA-501 的 upload / detect-fields / fix-symbol 半边）：
 * CSV 解析 → 列名清洗 → symbol/code 映射归一 → 按配置字段裁剪 → 落盘
 * （snapshot 覆盖写 / timeseries 按日分区）。
 *
 * <p><b>与上游的边界</b>：上游用 polars 读 CSV/Excel；本仓用原生 CSV 解析 +
 * Apache POI（poi-ooxml 5.4.1，{@code WorkbookFactory} 兼容 .xlsx/.xls）读 Excel，
 * 两条路径共用列名清洗 / 映射归一 / 裁剪 / 落盘链。CSV 侧与上游同口径——
 * UTF-8 优先、GB18030 系兜底解码、{@code (...) } 注释列名清洗加序号去重、
 * symbol_map/code_map 的 mapped/computed 两形态、instruments code→symbol 维表优先
 * 再 6 开头 .SH / 其余 .SZ 兜底。
 *
 * <p>上传上限 50MB（上游 {@code _MAX_UPLOAD_BYTES} 同值）；超限 413 语义由
 * adapter 侧以 400 拒面呈现（本仓 GlobalExceptionHandler 无 413 分支）。
 */
@Component
public class ExtDataFileExe {

    /** 上传上限（上游 _MAX_UPLOAD_BYTES 逐字）。 */
    public static final long MAX_UPLOAD_BYTES = 50L * 1024 * 1024;

    private static final Pattern SIX_DIGITS = Pattern.compile("^\\d{6}$");
    private static final Pattern SYMBOL_SHAPE = Pattern.compile("^\\d{6}\\.[A-Z]{2}$");
    private static final Pattern INTEGER = Pattern.compile("^[+-]?\\d+$");
    private static final Pattern NUMBER = Pattern.compile("^[+-]?(\\d+\\.?\\d*|\\.\\d+)([eE][+-]?\\d+)?$");
    private static final Set<String> BOOLEANS = Set.of("true", "false");
    private static final ZoneId CN = ZoneId.of("Asia/Shanghai");

    private final ExtDataStore store;
    private final ParquetInstrumentsRepository instruments;

    public ExtDataFileExe(ExtDataStore store, ParquetInstrumentsRepository instruments) {
        this.store = store;
        this.instruments = instruments;
    }

    // ── 上传 ────────────────────────────────────────────────────────────

    /**
     * 上传 CSV 写入扩展表（上游 {@code _upload_data} 对偶）。
     *
     * @param snapshotDate 体/查询参数里的 {@code snapshot_date}（可空 → 北京今日；
     *                     非空必须是 {@code YYYY-MM-DD}，否则 400）
     * @return {@code {status:"ok", rows, date}}
     */
    public Map<String, Object> upload(String configId, String filename, byte[] content, String snapshotDate) {
        ExtDataStore.ExtConfigData config = store.get(configId).orElseThrow(() ->
                new BizException("EXTDATA-404", "配置 '" + configId + "' 不存在"));
        String suffix = suffixOf(filename);
        if (!suffix.equals(".csv") && !suffix.equals(".xlsx") && !suffix.equals(".xls")) {
            throw new BizException("EXTDATA-002", "仅支持 CSV / Excel 文件");
        }
        if (content == null || content.length == 0) {
            throw new BizException("EXTDATA-002", "文件为空");
        }
        if (content.length > MAX_UPLOAD_BYTES) {
            throw new BizException("EXTDATA-002",
                    "文件过大(上限 " + (MAX_UPLOAD_BYTES / (1024 * 1024)) + "MB)");
        }

        List<String> header = new ArrayList<>();
        List<List<String>> raw = parseTable(suffix, content, header);
        List<String> columns = cleanColumnNames(header);
        List<Map<String, Object>> rows = toRowMaps(columns, raw);
        rows = applyConfigMapping(config, rows);

        // 配置声明的字段必须在数据里（symbol/code 可由映射自动生成，不参与校验）
        Set<String> declared = new LinkedHashSet<>(configuredFields(config));
        Set<String> present = rows.isEmpty() ? Set.of() : rows.get(0).keySet();
        List<String> missing = declared.stream()
                .filter(f -> !"symbol".equals(f) && !"code".equals(f))
                .filter(f -> !present.contains(f))
                .sorted()
                .toList();
        if (!missing.isEmpty()) {
            throw new BizException("EXTDATA-002", "上传数据缺少字段: " + String.join(", ", missing));
        }

        // 只保留配置声明的列（配置顺序；文件中多余列忽略）
        List<String> keep = List.copyOf(declared);
        List<Map<String, Object>> filtered = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            Map<String, Object> kept = new LinkedHashMap<>();
            for (String col : keep) {
                if (row.containsKey(col)) {
                    kept.put(col, row.get(col));
                }
            }
            filtered.add(kept);
        }

        LocalDate snap = snapshotDate == null || snapshotDate.isBlank()
                ? LocalDate.now(CN) : requireDate(snapshotDate);
        int written = write(config, filtered, keep, snap.toString());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "ok");
        out.put("rows", written);
        out.put("date", snap.toString());
        return out;
    }

    /**
     * 字段探测（上游 {@code _detect_fields} 对偶）：列名清洗后的字段推断
     * （dtype ∈ int/float/bool/string）+ 行数 + symbol/code 候选列。
     */
    public Map<String, Object> detectFields(String filename, byte[] content) {
        String suffix = suffixOf(filename);
        if (!suffix.equals(".csv") && !suffix.equals(".xlsx") && !suffix.equals(".xls")) {
            throw new BizException("EXTDATA-002", "仅支持 CSV / Excel 文件");
        }
        if (content == null || content.length == 0) {
            throw new BizException("EXTDATA-002", "文件为空");
        }
        if (content.length > MAX_UPLOAD_BYTES) {
            throw new BizException("EXTDATA-002",
                    "文件过大(上限 " + (MAX_UPLOAD_BYTES / (1024 * 1024)) + "MB)");
        }
        List<String> header = new ArrayList<>();
        List<List<String>> raw = parseTable(suffix, content, header);
        List<String> columns = cleanColumnNames(header);
        List<Map<String, Object>> rows = toRowMaps(columns, raw);

        List<Map<String, Object>> fields = new ArrayList<>();
        for (String col : columns) {
            fields.add(Map.of("name", col, "dtype", inferDtype(rows, col), "label", col));
        }
        List<String> symbolCandidates = new ArrayList<>();
        List<String> codeCandidates = new ArrayList<>();
        for (String col : columns) {
            List<String> sample = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                Object v = row.get(col);
                if (v != null) {
                    sample.add(String.valueOf(v).trim());
                }
                if (sample.size() >= 200) {
                    break;
                }
            }
            if (sample.isEmpty()) {
                continue;
            }
            long symHits = sample.stream().filter(v -> SYMBOL_SHAPE.matcher(v).matches()).count();
            long codeHits = sample.stream().filter(v -> SIX_DIGITS.matcher(v).matches()).count();
            if (symHits * 2 > sample.size()) {
                symbolCandidates.add(col);
            } else if (codeHits * 2 > sample.size()) {
                codeCandidates.add(col);
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("fields", fields);
        out.put("rows", rows.size());
        out.put("symbol_candidates", symbolCandidates);
        out.put("code_candidates", codeCandidates);
        return out;
    }

    /**
     * 代码格式修复（上游 {@code fix_symbol_format} 对偶）：把已有数据的 symbol 列
     * 归一为 {@code 代码.交易所}（维表优先、6 开头 .SH 兜底），返回重写文件数。
     */
    public int fixSymbol(String configId) {
        ExtDataStore.ExtConfigData config = store.get(configId).orElseThrow(() ->
                new BizException("EXTDATA-404", "配置 '" + configId + "' 不存在"));
        Map<String, String> lookup = instruments.all().values().stream()
                .filter(r -> r.code() != null && r.symbol() != null)
                .collect(Collectors.toMap(
                        ParquetInstrumentsRepository.InstrumentRow::code,
                        ParquetInstrumentsRepository.InstrumentRow::symbol, (a, b) -> a));
        List<String> fields = configuredFields(config);
        int fixedFiles = 0;
        if ("timeseries".equals(config.mode())) {
            for (String day : store.partitionDates(configId)) {
                List<Map<String, Object>> rows = store.readRows(configId, config.mode(), day);
                if (normalizeSymbols(rows, lookup)) {
                    // 键列前置同 withKeyColumns（重写不得把它刚归一的 symbol 剥掉）
                    store.writePartitionRows(configId, day,
                            withKeyColumns(fields, rows), rows);
                    fixedFiles++;
                }
            }
        } else {
            List<Map<String, Object>> rows = store.readSnapshotRows(configId);
            if (normalizeSymbols(rows, lookup)) {
                store.writeSnapshotRows(configId, withKeyColumns(fields, rows), rows);
                fixedFiles++;
            }
        }
        return fixedFiles;
    }

    /** symbol 列归一（返回是否真的改了，避免无谓重写）。 */
    private static boolean normalizeSymbols(List<Map<String, Object>> rows, Map<String, String> lookup) {
        boolean changed = false;
        for (Map<String, Object> row : rows) {
            Object v = row.get("symbol");
            if (v == null) {
                continue;
            }
            String fixed = normalizeSymbol(String.valueOf(v), lookup);
            if (!fixed.equals(String.valueOf(v))) {
                row.put("symbol", fixed);
                changed = true;
            }
        }
        return changed;
    }

    // ── 映射 / 归一 ─────────────────────────────────────────────────────

    /**
     * symbol/code 映射（上游 {@code apply_config_mapping} 逐条对偶）：
     * mapped 直取列值；computed 按 from 生成；最后统一归一 symbol。
     */
    List<Map<String, Object>> applyConfigMapping(ExtDataStore.ExtConfigData config,
                                                 List<Map<String, Object>> rows) {
        Map<String, String> lookup = instruments.all().values().stream()
                .filter(r -> r.code() != null && r.symbol() != null)
                .collect(Collectors.toMap(
                        ParquetInstrumentsRepository.InstrumentRow::code,
                        ParquetInstrumentsRepository.InstrumentRow::symbol, (a, b) -> a));
        Map<String, Object> symbolMap = asMap(plain(config.raw().path("symbol_map")));
        Map<String, Object> codeMap = asMap(plain(config.raw().path("code_map")));

        String symbolMappedCol = mappedCol(symbolMap);
        if (symbolMappedCol != null) {
            copyColumn(rows, symbolMappedCol, "symbol");
        }
        String codeMappedCol = mappedCol(codeMap);
        if (codeMappedCol != null) {
            copyColumn(rows, codeMappedCol, "code");
        }
        boolean anyHasSymbol = rows.stream().anyMatch(r -> r.containsKey("symbol"));
        boolean anyHasCode = rows.stream().anyMatch(r -> r.containsKey("code"));
        if (!anyHasSymbol && "computed".equals(str(symbolMap.get("type")))
                && "code".equals(str(symbolMap.get("from"))) && anyHasCode) {
            for (Map<String, Object> row : rows) {
                Object code = row.get("code");
                row.put("symbol", code == null ? null : normalizeSymbol(String.valueOf(code), lookup));
            }
        }
        if (!anyHasCode && "computed".equals(str(codeMap.get("type")))
                && "symbol".equals(str(codeMap.get("from")))) {
            for (Map<String, Object> row : rows) {
                Object symbol = row.get("symbol");
                row.put("code", symbol == null ? null : String.valueOf(symbol).split("\\.")[0]);
            }
        }
        for (Map<String, Object> row : rows) {
            if (row.containsKey("symbol") && !row.containsKey("code") && row.get("symbol") != null) {
                row.put("code", String.valueOf(row.get("symbol")).split("\\.")[0]);
            } else if (row.containsKey("code") && !row.containsKey("symbol") && row.get("code") != null) {
                row.put("symbol", normalizeSymbol(String.valueOf(row.get("code")), lookup));
            }
            if (row.get("symbol") != null) {
                row.put("symbol", normalizeSymbol(String.valueOf(row.get("symbol")), lookup));
            }
        }
        return rows;
    }

    /** symbol 归一（上游 {@code normalize_symbol} 逐条对偶）。 */
    static String normalizeSymbol(String value, Map<String, String> lookup) {
        if (value == null || value.isEmpty()) {
            return value;
        }
        String val = value.trim();
        if (val.contains(".")) {
            return val;
        }
        if (val.length() == 6 && val.chars().allMatch(Character::isDigit)) {
            String mapped = lookup.get(val);
            if (mapped != null) {
                return mapped;
            }
            return val.startsWith("6") ? val + ".SH" : val + ".SZ";
        }
        return val;
    }

    private static void copyColumn(List<Map<String, Object>> rows, String from, String to) {
        for (Map<String, Object> row : rows) {
            Object v = row.get(from);
            row.put(to, v == null ? null : String.valueOf(v));
        }
    }

    private static String mappedCol(Map<String, Object> map) {
        if (!"mapped".equals(str(map.get("type")))) {
            return null;
        }
        String col = str(map.get("col"));
        return col.isEmpty() ? null : col;
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    // ── 解析 ────────────────────────────────────────────────────────────

    /** 后缀（小写，含点）；无后缀 → ""。 */
    static String suffixOf(String filename) {
        String name = filename == null ? "" : filename.trim();
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot).toLowerCase(Locale.ROOT);
    }

    /** CSV / Excel 统一入口：首行写 headerOut，其余为数据记录（全字符串化）。 */
    static List<List<String>> parseTable(String suffix, byte[] content, List<String> headerOut) {
        if (".csv".equals(suffix)) {
            return parseCsv(decode(content), headerOut);
        }
        return parseExcel(content, headerOut);
    }

    /**
     * Excel 读取（上游 polars read_excel 对偶）：只取第一个 sheet，首行表头，
     * 单元格按 DataFormatter 取显示值（数值不丢精度、日期按单元格格式串化），
     * 公式取缓存值、空白/BLANK → null（不补零不补空串）。
     *
     * <p>{@code WorkbookFactory} 同时兼容 OOXML(.xlsx) 与 BIFF8(.xls)；
     * 损坏/加密/非表格内容 → 400 具体原因，不静默回空表。
     */
    static List<List<String>> parseExcel(byte[] content, List<String> headerOut) {
        DataFormatter formatter = new DataFormatter(Locale.ROOT);
        try (Workbook workbook = WorkbookFactory.create(new ByteArrayInputStream(content))) {
            Sheet sheet = workbook.getNumberOfSheets() > 0 ? workbook.getSheetAt(0) : null;
            if (sheet == null || sheet.getLastRowNum() < 0) {
                throw new BizException("EXTDATA-002", "Excel 文件没有工作表或为空");
            }
            int firstRow = sheet.getFirstRowNum();
            Row header = sheet.getRow(firstRow);
            if (header == null) {
                throw new BizException("EXTDATA-002", "Excel 首行表头为空");
            }
            int lastCol = header.getLastCellNum();
            if (lastCol <= 0) {
                throw new BizException("EXTDATA-002", "Excel 首行表头为空");
            }
            for (int c = 0; c < lastCol; c++) {
                headerOut.add(cellText(header.getCell(c), formatter));
            }
            List<List<String>> rows = new ArrayList<>();
            for (int r = firstRow + 1; r <= sheet.getLastRowNum(); r++) {
                Row row = sheet.getRow(r);
                if (row == null) {
                    rows.add(blankRow(lastCol));
                    continue;
                }
                List<String> record = new ArrayList<>();
                boolean any = false;
                for (int c = 0; c < lastCol; c++) {
                    String text = cellText(row.getCell(c), formatter);
                    record.add(text);
                    if (text != null && !text.isBlank()) {
                        any = true;
                    }
                }
                rows.add(any ? record : blankRow(lastCol));
            }
            return rows;
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            throw new BizException("EXTDATA-002",
                    "Excel 解析失败: " + SafeEcho.sanitize(
                            e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    private static List<String> blankRow(int width) {
        List<String> row = new ArrayList<>(width);
        for (int i = 0; i < width; i++) {
            row.add(null);
        }
        return row;
    }

    private static String cellText(Cell cell, DataFormatter formatter) {
        if (cell == null || cell.getCellType() == CellType.BLANK) {
            return null;
        }
        // FORMULA 单元格 formatCellValue 返回缓存的计算结果（上游 polars 亦读计算值）
        String text = formatter.formatCellValue(cell);
        return text == null || text.isEmpty() ? null : text;
    }

    /**
     * 字节 → 文本：UTF-8 严格解码优先，失败回退 GB18030（上游 ensure_utf8_csv 的
     * 编码链：utf-8 → gb18030/gbk/gb2312/big5，本仓取 gb18030 超集）。
     */
    static String decode(byte[] content) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(content)).toString();
        } catch (CharacterCodingException e) {
            try {
                return Charset.forName("GB18030").newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(content)).toString();
            } catch (CharacterCodingException e2) {
                throw new BizException("EXTDATA-002", "无法识别文件编码，请另存为 UTF-8 或 GBK 编码的 CSV");
            }
        }
    }

    /**
     * CSV 解析（RFC4180 子集：双引号包裹、{@code ""} 转义、CRLF/LF 行尾）。
     * 首行作为表头写入 {@code headerOut}；分隔符从首行自动判定（{@code , ; \t |}）。
     */
    static List<List<String>> parseCsv(String text, List<String> headerOut) {
        String body = text.startsWith("\uFEFF") ? text.substring(1) : text;
        char delimiter = detectDelimiter(body);
        List<List<String>> records = new ArrayList<>();
        List<String> field = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (quoted) {
                if (c == '"') {
                    if (i + 1 < body.length() && body.charAt(i + 1) == '"') {
                        cell.append('"');
                        i++;
                    } else {
                        quoted = false;
                    }
                } else {
                    cell.append(c);
                }
            } else if (c == '"' && cell.isEmpty()) {
                quoted = true;
            } else if (c == delimiter) {
                field.add(cell.toString());
                cell.setLength(0);
            } else if (c == '\n' || c == '\r') {
                if (c == '\r' && i + 1 < body.length() && body.charAt(i + 1) == '\n') {
                    i++;
                }
                field.add(cell.toString());
                cell.setLength(0);
                records.add(field);
                field = new ArrayList<>();
            } else {
                cell.append(c);
            }
        }
        if (cell.length() > 0 || !field.isEmpty()) {
            field.add(cell.toString());
            records.add(field);
        }
        if (records.isEmpty()) {
            throw new BizException("EXTDATA-002", "CSV 没有表头");
        }
        headerOut.addAll(records.get(0));
        return new ArrayList<>(records.subList(1, records.size()));
    }

    /** 分隔符：首行候选里出现次数最多者（全无命中退化为逗号）。 */
    static char detectDelimiter(String text) {
        int end = text.indexOf('\n');
        String firstLine = end < 0 ? text : text.substring(0, end);
        char best = ',';
        int bestCount = 0;
        for (char candidate : new char[]{',', ';', '\t', '|'}) {
            int count = 0;
            boolean quoted = false;
            for (int i = 0; i < firstLine.length(); i++) {
                char c = firstLine.charAt(i);
                if (c == '"') {
                    quoted = !quoted;
                } else if (!quoted && c == candidate) {
                    count++;
                }
            }
            if (count > bestCount) {
                best = candidate;
                bestCount = count;
            }
        }
        return best;
    }

    /**
     * 列名清洗（上游 {@code _clean_col_names}）：去掉 {@code (...)} 注释并 trim；
     * 清洗后重名加 {@code _2}/{@code _3} 序号（首个不加）。
     */
    static List<String> cleanColumnNames(List<String> header) {
        List<String> out = new ArrayList<>();
        Map<String, Integer> seen = new LinkedHashMap<>();
        for (String raw : header) {
            String name = raw == null ? "" : raw.replaceAll("\\([^)]*\\)", "").trim();
            int n = seen.getOrDefault(name, 0);
            seen.put(name, n + 1);
            out.add(n == 0 ? name : name + "_" + (n + 1));
        }
        return out;
    }

    /** 列名 + 记录 → 行 Map（缺失单元格 = null，不补空串）。 */
    static List<Map<String, Object>> toRowMaps(List<String> columns, List<List<String>> records) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (List<String> record : records) {
            if (record.size() == 1 && record.get(0).isBlank()) {
                continue;   // 尾部空行
            }
            Map<String, Object> row = new LinkedHashMap<>();
            for (int i = 0; i < columns.size(); i++) {
                String value = i < record.size() ? record.get(i) : null;
                row.put(columns.get(i), value == null || value.isEmpty() ? null : value);
            }
            rows.add(row);
        }
        return rows;
    }

    /** 列 dtype 推断（上游 polars 推断的简化：int/float/bool 全匹配才算，否则 string）。 */
    static String inferDtype(List<Map<String, Object>> rows, String column) {
        List<String> values = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Object v = row.get(column);
            if (v != null && !String.valueOf(v).isBlank()) {
                values.add(String.valueOf(v).trim());
            }
            if (values.size() >= 200) {
                break;
            }
        }
        if (values.isEmpty()) {
            return "string";
        }
        if (values.stream().allMatch(v -> INTEGER.matcher(v).matches())) {
            return "int";
        }
        if (values.stream().allMatch(v -> NUMBER.matcher(v).matches())) {
            return "float";
        }
        if (values.stream().allMatch(v -> BOOLEANS.contains(v.toLowerCase(Locale.ROOT)))) {
            return "bool";
        }
        return "string";
    }

    // ── 写入 ────────────────────────────────────────────────────────────

    /**
     * ingest 写入前的行归一（上游 {@code rows_to_parquet} → {@code apply_config_mapping}
     * 同口径）：symbol/code 由映射生成并归一为 {@code 代码.交易所}。
     */
    public List<Map<String, Object>> prepareRows(ExtDataStore.ExtConfigData config,
                                                 List<Map<String, Object>> rows) {
        return applyConfigMapping(config, rows);
    }

    /**
     * timeseries ingest：写入指定日分区，与已有行按 symbol(+time_field) 合并去重
     * （上游 unique(subset=key, keep="last") 同语义，同日多盘叠加而非覆盖）。
     */
    public int ingestTimeseries(ExtDataStore.ExtConfigData config, List<String> fieldOrder,
                                List<Map<String, Object>> rows, String date) {
        return write(config, rows, fieldOrder, date);
    }

    /** 落盘：timeseries → 该日分区（与已有行按 symbol(+时间列) 合并去重）；snapshot → 覆盖写。 */
    private int write(ExtDataStore.ExtConfigData config, List<Map<String, Object>> rows,
                      List<String> fieldOrder, String date) {
        List<String> columns = withKeyColumns(fieldOrder, rows);
        if (!"timeseries".equals(config.mode())) {
            return store.writeSnapshotRows(config.id(), columns, rows);
        }
        List<Map<String, Object>> merged = new ArrayList<>(store.readRows(config.id(), config.mode(), date));
        merged.addAll(rows);
        String timeField = str(asMap(plain(config.raw().path("pull"))).get("time_field"));
        List<String> key = timeField.isEmpty() ? List.of("symbol") : List.of("symbol", timeField);
        merged = dedupeKeepLast(merged, key);
        return store.writePartitionRows(config.id(), date, columns, merged);
    }

    /**
     * 键列前置（M140 端到端首触抓到的存量潜伏缺陷）：fields[] 未声明 symbol 的
     * 表（API 允许——上游 rows_to_parquet 保留行全列，本仓 write 侧「只保留声明
     * 列」的收紧把 symbol 一并剥掉），落盘后序列/评估面读 row.symbol 全空 →
     * 静默空结果。修复：prepared 行携带的键列（symbol/code，applyConfigMapping
     * 生成或归一的）在场即前置进 schema——与 preset fieldOrder 约定
     * [symbol, code, …声明字段] 同形，声明了的不重复。
     */
    private static List<String> withKeyColumns(List<String> fieldOrder,
                                               List<Map<String, Object>> rows) {
        boolean hasSymbol = rows.stream().anyMatch(r -> r.containsKey("symbol"));
        boolean hasCode = rows.stream().anyMatch(r -> r.containsKey("code"));
        List<String> out = new ArrayList<>(fieldOrder.size() + 2);
        if (hasSymbol) {
            out.add("symbol");
        }
        if (hasCode) {
            out.add("code");
        }
        for (String f : fieldOrder) {
            if (!out.contains(f)) {
                out.add(f);
            }
        }
        return out;
    }

    /** 按 key 去重（保留最后一条；上游 unique(subset=key, keep="last", maintain_order=True) 同语义）。 */
    private static List<Map<String, Object>> dedupeKeepLast(List<Map<String, Object>> rows, List<String> key) {
        Map<String, Integer> index = new LinkedHashMap<>();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            StringBuilder sb = new StringBuilder();
            for (String k : key) {
                sb.append(row.get(k) == null ? "\u0000" : String.valueOf(row.get(k))).append('\u0001');
            }
            String dedupeKey = sb.toString();
            Integer existing = index.get(dedupeKey);
            if (existing == null) {
                index.put(dedupeKey, out.size());
                out.add(row);
            } else {
                out.set(existing, row);
            }
        }
        return out;
    }

    private LocalDate requireDate(String raw) {
        try {
            LocalDate day = LocalDate.parse(raw.trim());
            if (!day.toString().equals(raw.trim())) {
                throw new IllegalArgumentException();
            }
            return day;
        } catch (RuntimeException e) {
            throw new BizException("EXTDATA-002", "日期格式错误: " + raw);
        }
    }

    private static List<String> configuredFields(ExtDataStore.ExtConfigData config) {
        List<String> out = new ArrayList<>();
        var fields = config.raw().path("fields");
        if (fields.isArray()) {
            for (var f : fields) {
                String name = f.path("name").asText("");
                if (!name.isBlank()) {
                    out.add(name);
                }
            }
        }
        if (out.isEmpty()) {
            out.add("symbol");
        }
        return out;
    }

    private static final ObjectMapper VALUE_MAPPER =
            new ObjectMapper();

    private static Object plain(Object node) {
        if (node instanceof JsonNode n) {
            return VALUE_MAPPER.convertValue(n, Object.class);
        }
        return node;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return value instanceof Map ? (Map<String, Object>) value : Map.of();
    }
}
