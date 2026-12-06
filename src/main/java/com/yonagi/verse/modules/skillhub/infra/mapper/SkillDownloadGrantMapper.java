package com.yonagi.verse.modules.skillhub.infra.mapper;

import org.apache.ibatis.annotations.Mapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yonagi.verse.modules.skillhub.infra.entity.SkillDownloadGrantDO;

/** 指定版本的短效下载能力，只保存凭据散列的单表持久化访问。 */
@Mapper
public interface SkillDownloadGrantMapper extends BaseMapper<SkillDownloadGrantDO> {
}
