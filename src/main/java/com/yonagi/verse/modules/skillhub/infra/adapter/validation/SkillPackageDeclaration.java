package com.yonagi.verse.modules.skillhub.infra.adapter.validation;

/** 完成安全YAML解析后的最小包声明。 */
record SkillPackageDeclaration(String name, String description, String markdown) {
}
