package com.yonagi.verse.modules.skillhub.infra.mapper;

import org.apache.ibatis.annotations.Mapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yonagi.verse.modules.skillhub.infra.entity.SkillCommentReactionDO;

/** 反应事实持久化，唯一键保证每用户每评论一条。 */
@Mapper
public interface SkillCommentReactionMapper extends BaseMapper<SkillCommentReactionDO> {
}
