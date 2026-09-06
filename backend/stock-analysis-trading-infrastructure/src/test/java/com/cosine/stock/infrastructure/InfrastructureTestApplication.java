package com.cosine.stock.infrastructure;

import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 仅测试用：为 @DataJdbcTest 切片提供 @SpringBootConfiguration 锚点。
 * infrastructure 模块自身按 COLA 规范不含启动类。
 */
@SpringBootApplication
public class InfrastructureTestApplication {
}
