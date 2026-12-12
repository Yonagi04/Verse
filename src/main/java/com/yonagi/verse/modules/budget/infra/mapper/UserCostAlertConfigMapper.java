package com.yonagi.verse.modules.budget.infra.mapper;

import org.apache.ibatis.annotations.Mapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yonagi.verse.modules.budget.infra.entity.UserCostAlertConfigDO;

@Mapper
public interface UserCostAlertConfigMapper extends BaseMapper<UserCostAlertConfigDO> { }
