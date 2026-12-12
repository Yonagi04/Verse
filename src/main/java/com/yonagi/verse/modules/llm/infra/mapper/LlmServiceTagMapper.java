package com.yonagi.verse.modules.llm.infra.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceTagDO;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface LlmServiceTagMapper extends BaseMapper<LlmServiceTagDO> {
}
