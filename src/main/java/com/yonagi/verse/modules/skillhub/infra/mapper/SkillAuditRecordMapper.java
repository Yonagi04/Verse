package com.yonagi.verse.modules.skillhub.infra.mapper;

import org.apache.ibatis.annotations.Mapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yonagi.verse.modules.skillhub.infra.entity.SkillAuditRecordDO;

/** 发布与下架等领域操作审计，不保存包正文或秘密的单表持久化访问。 */
@Mapper
public interface SkillAuditRecordMapper extends BaseMapper<SkillAuditRecordDO> {
}
