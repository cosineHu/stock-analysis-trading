package com.cosine.stock.domain.market;

import java.util.Set;

/**
 * thscode 规范化（ADR-0003）：内部唯一标的标识 = 6 位代码 + 交易所后缀。
 * 6xxxxx → .SH；0/3xxxxx → .SZ；4/8xxxxx → .BJ（920xxx 北交所新段亦归 .BJ）。
 * 裸 6 位代码按首位推断后缀；带后缀的只校验不重写。
 */
public final class Thscode {

    private static final Set<String> SUFFIXES = Set.of(".SH", ".SZ", ".BJ");

    private Thscode() {
    }

    /** 规范化为 thscode；无法推断/非法时抛 IllegalArgumentException。 */
    public static String normalize(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("symbol is blank");
        }
        String s = raw.trim().toUpperCase();
        if (s.length() == 9 && SUFFIXES.contains(s.substring(6))) {
            requireDigits(s.substring(0, 6), s);
            return s;
        }
        if (s.length() == 6) {
            requireDigits(s, s);
            return s + suffixFor(s);
        }
        throw new IllegalArgumentException("not a thscode-compatible symbol: " + raw);
    }

    /** 是否可规范化（不抛错）。 */
    public static boolean isValid(String raw) {
        try {
            normalize(raw);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static String suffixFor(String code) {
        if (code.startsWith("900")) {
            return ".SH";   // 沪市 B 股
        }
        if (code.startsWith("200")) {
            return ".SZ";   // 深市 B 股
        }
        return switch (code.charAt(0)) {
            case '6' -> ".SH";
            case '0', '3' -> ".SZ";
            case '4', '8', '9' -> ".BJ";   // 920xxx 北交所新段
            default -> throw new IllegalArgumentException("cannot infer exchange for code: " + code);
        };
    }

    private static void requireDigits(String code, String original) {
        if (!code.chars().allMatch(Character::isDigit)) {
            throw new IllegalArgumentException("not a thscode-compatible symbol: " + original);
        }
    }
}
