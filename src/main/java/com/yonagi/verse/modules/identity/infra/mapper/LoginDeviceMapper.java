package com.yonagi.verse.modules.identity.infra.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yonagi.verse.modules.identity.infra.entity.LoginDeviceDO;
import org.apache.ibatis.annotations.Mapper;

/**
 * @author Yonagi
 * @version 1.0
 * @program Verse
 * @description
 * @date 2026/08/09 15:01
 */
@Mapper
public interface LoginDeviceMapper extends BaseMapper<LoginDeviceDO> {
}
