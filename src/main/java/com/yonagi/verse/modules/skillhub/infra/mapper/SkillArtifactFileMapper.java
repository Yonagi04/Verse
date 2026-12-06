package com.yonagi.verse.modules.skillhub.infra.mapper;

import org.apache.ibatis.annotations.Mapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yonagi.verse.modules.skillhub.infra.entity.SkillArtifactFileDO;

/** 不可变制品内的文件清单，不承担文件访问授权的单表持久化访问。 */
@Mapper
public interface SkillArtifactFileMapper extends BaseMapper<SkillArtifactFileDO> {
}
