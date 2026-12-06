package com.yonagi.verse.modules.identity.infra.mapper;
import org.apache.ibatis.annotations.Mapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yonagi.verse.modules.identity.infra.entity.UserExternalBindingDO;
@Mapper
public interface UserExternalBindingMapper extends BaseMapper<UserExternalBindingDO> { }
