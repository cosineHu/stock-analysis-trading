package com.cosine.stock.adapter.web.tsp;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.market.executor.SectorRotationExe;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 盘中板块切换走势（撤 SECTOR-501；上游 api/sector_rotation.py get_rotation）。
 * Query 契约与上游逐条同形：kind 二选一、flow 资金流扩展列（表id.列名）、
 * top∈[5,100]、bucket∈{1,5,15}、series_names/exclude_sectors 为 JSON 字符串
 * 数组参数（非法 400——上游 _parse_str_array 同语义）、auto_rows∈[1,20]、
 * sort_by 六维。数据不可用返回明确 no_data/empty 状态与原因，不静默。
 */
@RestController
public class SectorRotationTspController {

    private final SectorRotationExe sectorRotation;

    public SectorRotationTspController(SectorRotationExe sectorRotation) {
        this.sectorRotation = sectorRotation;
    }

    @GetMapping("/api/sector-rotation")
    public Map<String, Object> sectorRotation(
            @RequestParam(required = false, defaultValue = "concept") String kind,
            @RequestParam(required = false) String flow,
            @RequestParam(required = false) Integer top,
            @RequestParam(required = false) Integer bucket,
            @RequestParam(required = false) String series_names,
            @RequestParam(required = false) String exclude_sectors,
            @RequestParam(required = false) Integer auto_rows,
            @RequestParam(required = false, defaultValue = "activity") String sort_by) {
        return sectorRotation.build(kind, flow, top, bucket,
                parseStrArray(series_names, "series_names"),
                parseStrArray(exclude_sectors, "exclude_sectors"),
                auto_rows, sort_by);
    }

    /** 上游 _parse_str_array：JSON 字符串数组参数（strip + 去空），非法 400。 */
    private static List<String> parseStrArray(String raw, String paramName) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        JsonNode parsed;
        try {
            parsed = new ObjectMapper().readTree(raw);
        } catch (Exception e) {
            throw new BizException("BAD_SHAPE", paramName + " 需为 JSON 字符串数组");
        }
        if (!parsed.isArray()) {
            throw new BizException("BAD_SHAPE", paramName + " 需为 JSON 字符串数组");
        }
        List<String> out = new ArrayList<>();
        for (var item : parsed) {
            if (!item.isTextual()) {
                throw new BizException("BAD_SHAPE", paramName + " 需为字符串数组");
            }
            out.add(item.asText());
        }
        return out;
    }
}
