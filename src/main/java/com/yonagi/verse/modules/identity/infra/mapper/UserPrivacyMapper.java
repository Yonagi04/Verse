package com.yonagi.verse.modules.identity.infra.mapper;

import org.apache.ibatis.annotations.Mapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yonagi.verse.modules.identity.infra.entity.UserPrivacyDO;

/**
 * @author Yonagi
 * @version 1.0
 * @program Verse
 * @description
 * @date 2026/08/15 10:44
 */
@Mapper
public interface UserPrivacyMapper extends BaseMapper<UserPrivacyDO> {
}
