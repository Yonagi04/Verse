package com.yonagi.verse.modules.usage.api;

/**
 * 成本对账生效开关查询端口，由预算域实现，供用量投影判断是否读取对账更正视图。
 */
public interface ReconciliationSwitchPort {

    /** 返回当前环境成本对账是否已激活（按数据库代次判断）。 */
    boolean enabled();
}
