package com.yonagi.verse.common.security;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 标记必须在用户级分布式安全锁内串行执行并复核当前登录会话的方法。
 *
 * <p>被标注方法的首个参数必须为目标账号的 {@code Long userId}；
 * {@link UserSecurityMutationAspect} 负责在进入事务前先加锁并在提交后释放。</p>
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface UserSecuritySerialized {
}
