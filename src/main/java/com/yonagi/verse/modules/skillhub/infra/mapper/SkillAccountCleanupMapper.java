package com.yonagi.verse.modules.skillhub.infra.mapper;

import org.apache.ibatis.annotations.Mapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yonagi.verse.modules.skillhub.infra.entity.SkillAccountCleanupDO;

/** 注销后的本域处置进度，区分可执行任务与等待保留政策的单表持久化访问。 */
@Mapper
public interface SkillAccountCleanupMapper extends BaseMapper<SkillAccountCleanupDO> {
}
