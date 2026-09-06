package com.cosine.stock.infrastructure.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.data.convert.ReadingConverter;
import org.springframework.core.convert.converter.Converter;
import org.springframework.data.jdbc.repository.config.AbstractJdbcConfiguration;
import org.postgresql.util.PGobject;

import java.util.List;

/**
 * Spring Data JDBC 持久化配置。
 *
 * JSONB 映射策略：
 * 写侧 —— PG JDBC 连接参数 stringtype=unspecified（String 以未指定类型发送，
 * 服务端按列类型 jsonb 推断，见 application.yaml / Testcontainers URL）；
 * 读侧 —— jsonb 列返回 PGobject，经 userConverters 注册的读取转换器转回 String。
 *
 * 注意：SD-JDBC 4.x 不从上下文收集 Converter Bean，自定义转换器必须通过
 * 覆盖 AbstractJdbcConfiguration#userConverters() 注册；
 * 本类的存在同时使 Boot 的 SpringBootJdbcConfiguration 自动退位
 * （@ConditionalOnMissingBean(JdbcRepositoryConfigExtension)）。
 */
@Configuration(proxyBeanMethods = false)
public class PersistenceConfig extends AbstractJdbcConfiguration {

    @Override
    protected List<?> userConverters() {
        return List.of(new JsonbToStringConverter());
    }

    @ReadingConverter
    static class JsonbToStringConverter implements Converter<PGobject, String> {

        @Override
        public String convert(PGobject source) {
            return source.getValue();
        }
    }
}
