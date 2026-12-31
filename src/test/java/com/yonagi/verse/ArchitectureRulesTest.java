package com.yonagi.verse;

import com.baomidou.mybatisplus.extension.service.IService;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import com.tngtech.archunit.library.dependencies.SlicesRuleDefinition;
import org.apache.ibatis.annotations.Mapper;
import org.springframework.web.bind.annotation.RestController;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * 后端 Modular Monolith 架构适应度守卫测试。
 *
 * <p>全部 10 条架构规则均为硬阻断（无冻结例外），强制守护公共底座纯洁性、
 * 跨模块 {@code .api} 契约边界、模块间无环依赖与分层依赖方向。</p>
 */
@AnalyzeClasses(packages = "com.yonagi.verse", importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureRulesTest {

    private static final String MODULES_PREFIX = "com.yonagi.verse.modules.";

    @ArchTest
    static final ArchRule COMMON_SHOULD_NOT_DEPEND_ON_BUSINESS_PACKAGES =
            noClasses().that().resideInAPackage("com.yonagi.verse.common..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "com.yonagi.verse.controller..", "com.yonagi.verse.service..", "com.yonagi.verse.dao..",
                            "com.yonagi.verse.dto..", "com.yonagi.verse.adapter..", "com.yonagi.verse.job..",
                            "com.yonagi.verse.modules..");

    @ArchTest
    static final ArchRule PERSISTENCE_SHOULD_NOT_DEPEND_ON_WEB_OR_DTO =
            noClasses().that().resideInAnyPackage("..infra.mapper..", "..infra.entity..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "com.yonagi.verse.controller..", "com.yonagi.verse.dto..", "com.yonagi.verse..web..");

    @ArchTest
    static final ArchRule WEB_SHOULD_NOT_DEPEND_ON_PERSISTENCE =
            noClasses().that().resideInAPackage("com.yonagi.verse..web..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "..infra.mapper..", "..infra.entity..");

    @ArchTest
    static final ArchRule SERVICES_SHOULD_NOT_DEPEND_ON_JAKARTA_SERVLET =
            noClasses().that().resideInAPackage("..service..")
                    .should().dependOnClassesThat().resideInAPackage("jakarta.servlet..");

    @ArchTest
    static final ArchRule NO_MYBATIS_PLUS_ISERVICE_OR_SERVICE_IMPL_LEAKAGE =
            noClasses().that().resideInAPackage("com.yonagi.verse..")
                    .should().beAssignableTo(IService.class)
                    .orShould().beAssignableTo(ServiceImpl.class);

    @ArchTest
    static final ArchRule NO_SERVICE_IMPL_PACKAGE =
            noClasses().should().resideInAPackage("..service.impl..");

    @ArchTest
    static final ArchRule MODULES_SHOULD_BE_FREE_OF_CYCLES =
            SlicesRuleDefinition.slices()
                    .matching("com.yonagi.verse.modules.(*)..")
                    .should().beFreeOfCycles();

    @ArchTest
    static final ArchRule CROSS_MODULE_DEPENDENCIES_MUST_ONLY_TARGET_API =
            classes().that().resideInAPackage("com.yonagi.verse.modules..")
                    .should(onlyAccessOtherModulesApi());

    @ArchTest
    static final ArchRule REST_CONTROLLERS_MUST_RESIDE_IN_WEB_PACKAGE =
            classes().that().areAnnotatedWith(RestController.class)
                    .should().resideInAPackage("com.yonagi.verse..web..");

    @ArchTest
    static final ArchRule MAPPERS_MUST_RESIDE_IN_INFRA_MAPPER_OR_COMMON_PERSISTENCE =
            classes().that().areAnnotatedWith(Mapper.class)
                    .should().resideInAnyPackage(
                            "..infra.mapper..",
                            "com.yonagi.verse.common.async.outbox..",
                            "com.yonagi.verse.common.messaging..");

    @ArchTest
    static final ArchRule LLM_ROUTING_DOMAIN_SHOULD_NOT_DEPEND_ON_ONNX_OR_INFRA =
            noClasses().that().resideInAPackage("com.yonagi.verse.modules.llm.domain.routing..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "ai.onnxruntime..",
                            "com.yonagi.verse.modules.llm.infra..");

    @ArchTest
    static final ArchRule LLM_DOMAIN_SHOULD_NOT_DEPEND_ON_ONNX =
            noClasses().that().resideInAPackage("com.yonagi.verse.modules.llm.domain..")
                    .should().dependOnClassesThat().resideInAnyPackage("ai.onnxruntime..");

    private static ArchCondition<JavaClass> onlyAccessOtherModulesApi() {
        return new ArchCondition<>("only depend on another module's api package") {
            @Override
            public void check(JavaClass item, ConditionEvents events) {
                String sourceModule = moduleName(item.getPackageName());
                if (sourceModule == null) {
                    return;
                }
                item.getDirectDependenciesFromSelf().forEach(dep -> {
                    String targetPkg = dep.getTargetClass().getPackageName();
                    String targetModule = moduleName(targetPkg);
                    if (targetModule != null && !targetModule.equals(sourceModule)
                            && !isApiPackage(targetPkg, targetModule)) {
                        String message = String.format("%s (%s) depends on non-api class %s (%s)",
                                item.getName(), sourceModule, dep.getTargetClass().getName(), targetModule);
                        events.add(SimpleConditionEvent.violated(dep, message));
                    }
                });
            }
        };
    }

    private static String moduleName(String packageName) {
        if (!packageName.startsWith(MODULES_PREFIX)) {
            return null;
        }
        String rest = packageName.substring(MODULES_PREFIX.length());
        int dot = rest.indexOf('.');
        return dot < 0 ? rest : rest.substring(0, dot);
    }

    private static boolean isApiPackage(String packageName, String moduleName) {
        String apiPrefix = MODULES_PREFIX + moduleName + ".api";
        return packageName.equals(apiPrefix) || packageName.startsWith(apiPrefix + ".");
    }
}
