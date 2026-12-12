package com.yonagi.verse.modules.skillhub.infra.adapter.validation;

import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.modules.skillhub.domain.SkillErrorCodeEnum;
import com.yonagi.verse.modules.skillhub.web.dto.SkillValidationIssueDTO;
import com.yonagi.verse.modules.skillhub.domain.port.SkillPackageInspector;
import com.yonagi.verse.modules.skillhub.domain.port.SkillValidationReport;
import com.yonagi.verse.modules.skillhub.infra.adapter.validation.exception.SkillPackageValidationException;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/** 复用导入工作线程直接校验，不创建脱离工作槽位的超时后台任务。 */
@Component
public class SkillInProcessInspector implements SkillPackageInspector {
    private final AtomicBoolean closed = new AtomicBoolean();
    private final SkillPackageValidator validator = new SkillPackageValidator();

    @Override
    public SkillValidationReport inspect(byte[] archive, BooleanSupplier leaseValid) {
        SkillValidationControl control = new SkillValidationControl(() -> !closed.get() && leaseValid.getAsBoolean());
        try {
            control.check();
            SkillValidationReport result = parse(archive, control);
            control.check();
            return result;
        } catch (SkillValidationCancelledException exception) {
            throw new ServerException("Skill校验已取消或超过执行预算", SkillErrorCodeEnum.UNAVAILABLE);
        }
    }

    /** 停机不再接受新解析，进行中的解析在下一检查点退出。 */
    @PreDestroy
    public void close() {
        closed.set(true);
    }

    private SkillValidationReport parse(byte[] archive, SkillValidationControl control) {
        try {
            return validator.validate(archive, control);
        } catch (SkillPackageValidationException exception) {
            return rejected(archive, exception.getCode(), exception.getRelativePath(), control);
        } catch (IOException exception) {
            return rejected(archive, "INVALID_ARCHIVE", null, control);
        }
    }

    private SkillValidationReport rejected(byte[] archive, String code, String path, SkillValidationControl control) {
        control.check();
        return new SkillValidationReport(SkillPackageValidator.hash(archive == null ? new byte[0] : archive, control),
                false, code, null, null, null, null, null, null, null, 0L, List.of(), path == null ? List.of()
                : List.of(new SkillValidationIssueDTO(code, path, null,
                        "此文件未通过静态检查，请核对声明和本地资源引用")));
    }
}
