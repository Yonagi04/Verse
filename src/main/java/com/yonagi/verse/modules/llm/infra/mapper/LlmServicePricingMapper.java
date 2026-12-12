package com.yonagi.verse.modules.llm.infra.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yonagi.verse.modules.llm.infra.entity.LlmServicePricingDO;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface LlmServicePricingMapper extends BaseMapper<LlmServicePricingDO> {
}
