package com.yonagi.verse.modules.skillhub.infra.mapper;

import org.apache.ibatis.annotations.Mapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yonagi.verse.modules.skillhub.infra.entity.SkillVersionDO;

import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** 已批准的不可变内容版本及作者声明的单表持久化访问。 */
@Mapper
public interface SkillVersionMapper extends BaseMapper<SkillVersionDO> {
    /**
     * @param versionId 已持账号、发布者、Skill锁的版本
     * @return 当前读并持有版本锁
     */
    @Select(
            "SELECT"
                + " version_id,skill_id,version_label,artifact_id,approved_submission_id,status,release_notes,"
                + "version_type,release_number,draft_number,sequence_number,display_revision_id,source_draft_version_id,"
                + "diff_base_version_id,added_count,modified_count,deleted_count,published_by,publish_key,publish_request_hash,declarations_json,published_at,create_time,update_time"
                + " FROM t_skill_version WHERE version_id=#{versionId} FOR UPDATE")
    SkillVersionDO selectByIdForUpdate(@Param("versionId") Long versionId);
}
