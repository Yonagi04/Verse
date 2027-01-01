package com.yonagi.verse.modules.llm.infra.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yonagi.verse.modules.llm.infra.entity.LlmRouteGroupModelDO;
import org.apache.ibatis.annotations.Mapper;

/**
 * 自定义命名路由组显式候选模型关联 Mapper。
 */
@Mapper
public interface LlmRouteGroupModelMapper extends BaseMapper<LlmRouteGroupModelDO> {
}
