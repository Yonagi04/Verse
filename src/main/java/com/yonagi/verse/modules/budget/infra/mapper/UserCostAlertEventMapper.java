package com.yonagi.verse.modules.budget.infra.mapper;

import org.apache.ibatis.annotations.Mapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yonagi.verse.modules.budget.infra.entity.UserCostAlertEventDO;

@Mapper
public interface UserCostAlertEventMapper extends BaseMapper<UserCostAlertEventDO> { }
