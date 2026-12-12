package com.yonagi.verse.modules.identity.infra.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yonagi.verse.modules.identity.infra.entity.LoginHistoryDO;
import org.apache.ibatis.annotations.Mapper;

/**
 * @author Yonagi
 * @version 1.0
 * @program Verse
 * @description
 * @date 2026/08/09 18:36
 */
@Mapper
public interface LoginHistoryMapper extends BaseMapper<LoginHistoryDO> {
}
