package com.yonagi.verse.common.cache;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** 静态登记写解析器的表和写语句标识，启动发现不创建业务 Bean。 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface QueryMutationBinding {
    /** 允许解析的完整目标表集合。 */
    String[] tables();

    /** 兼容用完整写语句标识；新代码优先使用类型安全的 {@link #mappings()}。 */
    String[] statementIds() default {};

    /** 类型安全的 Mapper 写语句绑定，启动时校验方法真实存在并自动拼装完整 statementId。 */
    MapperBinding[] mappings() default {};

    /** 单个 Mapper 接口及其受管写方法声明。 */
    @Retention(RetentionPolicy.RUNTIME)
    @Documented
    @interface MapperBinding {
        /** MyBatis Mapper 接口类型。 */
        Class<?> mapper();

        /** 该 Mapper 下绑定的方法名集合。 */
        String[] methods();
    }
}
