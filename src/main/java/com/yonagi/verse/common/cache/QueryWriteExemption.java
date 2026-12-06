package com.yonagi.verse.common.cache;

import java.lang.reflect.Method;

/**
 * 类型安全的缓存写栅栏精确豁免声明。
 *
 * <p>仅允许对明确不进入结果缓存且固定 SQL 的高频统计/时间戳写语句注册豁免，
 * 构造阶段校验目标 Mapper 方法真实存在，防止重构后静默漂移。</p>
 */
public interface QueryWriteExemption {

    /** 目标 Mapper 接口类型。 */
    Class<?> mapper();

    /** 目标 Mapper 方法名。 */
    String methodName();

    /** 允许豁免的精确规范化 SQL（空白折叠后大小写无关精确比对）。 */
    String expectedNormalizedSql();

    /** 返回完整的 MyBatis MappedStatement ID。 */
    default String statementId() {
        return mapper().getName() + "." + methodName();
    }

    /** 校验声明的 Mapper 接口与方法真实存在，启动即失败。 */
    default void validate() {
        Class<?> mapperType = mapper();
        String method = methodName();
        if (mapperType == null || !mapperType.isInterface() || method == null || method.isBlank()
                || expectedNormalizedSql() == null || expectedNormalizedSql().isBlank()) {
            throw new IllegalStateException("写缓存豁免声明不完整: " + getClass().getName());
        }
        for (Method candidate : mapperType.getMethods()) {
            if (candidate.getName().equals(method)) {
                return;
            }
        }
        throw new IllegalStateException("写缓存豁免声明的方法不存在: " + statementId());
    }
}
