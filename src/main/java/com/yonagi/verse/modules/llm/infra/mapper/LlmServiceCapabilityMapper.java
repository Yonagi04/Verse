package com.yonagi.verse.modules.llm.infra.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceCapabilityDO;
import org.apache.ibatis.annotations.Mapper;

/** 模型能力绑定存储。 */
@Mapper
public interface LlmServiceCapabilityMapper extends BaseMapper<LlmServiceCapabilityDO> {
}
