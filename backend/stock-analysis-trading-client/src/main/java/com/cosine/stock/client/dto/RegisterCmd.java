package com.cosine.stock.client.dto;

/**
 * 注册命令（§9.2）。密码仅在此命令对象中短暂存在明文，落库前即被 BCrypt 哈希。
 */
public record RegisterCmd(String username, String password, String nickname, String inviteCode) {
}
