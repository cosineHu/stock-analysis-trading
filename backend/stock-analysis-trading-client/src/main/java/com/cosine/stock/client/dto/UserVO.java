package com.cosine.stock.client.dto;

/**
 * 用户信息视图（不含密码哈希）。
 */
public record UserVO(Long id, String username, String nickname, String role) {
}
