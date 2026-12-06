package com.yonagi.verse.modules.tenant.infra.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yonagi.verse.modules.tenant.infra.entity.CounterEventDO;
import org.apache.ibatis.annotations.Mapper;

/**
 * @author Yonagi
 */
@Mapper
public interface CounterEventMapper extends BaseMapper<CounterEventDO> {
}
