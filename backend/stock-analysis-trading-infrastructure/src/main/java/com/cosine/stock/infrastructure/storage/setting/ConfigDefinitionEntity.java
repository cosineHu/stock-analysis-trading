package com.cosine.stock.infrastructure.storage.setting;

import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.PersistenceCreator;
import org.springframework.data.relational.core.mapping.Table;

@Table("config_definitions")
public class ConfigDefinitionEntity {

    @Id
    private final String configKey;
    private final String category;
    private final String valueType;
    private final String defaultValue;
    private final String scope;
    private final String validationRule;
    private final String description;
    private final Integer sort;

    public ConfigDefinitionEntity(String configKey, String category, String valueType,
                                  String defaultValue, String scope, String description, Integer sort) {
        this.configKey = configKey;
        this.category = category;
        this.valueType = valueType;
        this.defaultValue = defaultValue;
        this.scope = scope == null ? "USER" : scope;
        this.validationRule = null;
        this.description = description;
        this.sort = sort == null ? 0 : sort;
    }

    @PersistenceCreator
    public ConfigDefinitionEntity(String configKey, String category, String valueType,
                                  String defaultValue, String scope, String validationRule,
                                  String description, Integer sort) {
        this.configKey = configKey;
        this.category = category;
        this.valueType = valueType;
        this.defaultValue = defaultValue;
        this.scope = scope;
        this.validationRule = validationRule;
        this.description = description;
        this.sort = sort;
    }

    public String getConfigKey() {
        return configKey;
    }

    public String getCategory() {
        return category;
    }

    public String getValueType() {
        return valueType;
    }

    public String getDefaultValue() {
        return defaultValue;
    }

    public String getScope() {
        return scope;
    }

    public String getValidationRule() {
        return validationRule;
    }

    public String getDescription() {
        return description;
    }

    public Integer getSort() {
        return sort;
    }
}
