package com.yonagi.verse.modules.skillhub.infra.mapper;

import org.apache.ibatis.annotations.Mapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yonagi.verse.modules.skillhub.infra.entity.SkillSubmissionDO;

/** 提交后冻结的发布快照及处理结果的单表持久化访问。 */
@Mapper
public interface SkillSubmissionMapper extends BaseMapper<SkillSubmissionDO> {
}
