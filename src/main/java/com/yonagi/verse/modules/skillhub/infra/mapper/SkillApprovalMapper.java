package com.yonagi.verse.modules.skillhub.infra.mapper;

import org.apache.ibatis.annotations.Mapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yonagi.verse.modules.skillhub.infra.entity.SkillApprovalDO;

/** 提交审批单据与决定事实，不定义审核流程的单表持久化访问。 */
@Mapper
public interface SkillApprovalMapper extends BaseMapper<SkillApprovalDO> {
}
