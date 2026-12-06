package com.yonagi.verse.common.messaging.provider;

import com.yonagi.verse.common.messaging.model.EmailSendReqDTO;
import com.yonagi.verse.common.messaging.model.MessageSubmissionRespDTO;

public interface EmailProvider {
    String name();
    default void validate(EmailSendReqDTO request) { }
    MessageSubmissionRespDTO send(EmailSendReqDTO request);
}
