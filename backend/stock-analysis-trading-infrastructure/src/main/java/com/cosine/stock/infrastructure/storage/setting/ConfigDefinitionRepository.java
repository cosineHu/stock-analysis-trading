package com.cosine.stock.infrastructure.storage.setting;

import org.springframework.data.repository.CrudRepository;

import java.util.List;

public interface ConfigDefinitionRepository extends CrudRepository<ConfigDefinitionEntity, String> {

    List<ConfigDefinitionEntity> findByCategoryOrderBySort(String category);
}
