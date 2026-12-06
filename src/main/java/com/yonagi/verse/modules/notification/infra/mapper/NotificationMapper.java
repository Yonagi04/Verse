package com.yonagi.verse.modules.notification.infra.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yonagi.verse.modules.notification.infra.entity.NotificationDO;
import org.apache.ibatis.annotations.Mapper;

/**
 * @author Yonagi
 * @version 1.0
 * @program Verse
 * @description
 * @date 2026/08/01 21:31
 */
@Mapper
public interface NotificationMapper extends BaseMapper<NotificationDO> {
}
