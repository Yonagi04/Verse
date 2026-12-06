package com.yonagi.verse.modules.skillhub.infra.mapper;

import org.apache.ibatis.annotations.Mapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yonagi.verse.modules.skillhub.infra.entity.SkillIdempotencyRecordDO;

/** 关键命令的幂等回执，不替代长期业务唯一约束的单表持久化访问。 */
@Mapper
public interface SkillIdempotencyRecordMapper extends BaseMapper<SkillIdempotencyRecordDO> {
}
