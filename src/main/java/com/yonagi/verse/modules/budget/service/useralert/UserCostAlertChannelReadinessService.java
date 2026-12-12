package com.yonagi.verse.modules.budget.service.useralert;

import com.yonagi.verse.common.messaging.MessagingProperties;
import com.yonagi.verse.common.messaging.MessageRequestValidation;
import com.yonagi.verse.common.util.*;
import com.yonagi.verse.modules.identity.api.UserDirectoryPort.UserContactView;
import com.yonagi.verse.modules.budget.web.dto.UserCostAlertSettingsRespDTO.ChannelReadiness;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import java.util.*;

@Service @RequiredArgsConstructor
public class UserCostAlertChannelReadinessService {
    private final MessagingProperties properties;
    private final AesUtil aes;
    public List<ChannelReadiness> readiness(UserContactView user) {
        return List.of(new ChannelReadiness("IN_APP",true,null,null),channel("SMS",user),channel("EMAIL",user));
    }
    public String contact(UserContactView user,String channel) {
        String encrypted="SMS".equals(channel) ? user.phone() : user.email();
        return encrypted==null || encrypted.isBlank() ? null : aes.decrypt(encrypted);
    }
    public String hash(UserContactView user,String channel) { return "SMS".equals(channel) ? user.phoneHash() : user.emailHash(); }
    private ChannelReadiness channel(String channel,UserContactView user) {
        try {
            String contact=contact(user,channel);
            boolean sms="SMS".equals(channel);
            String provider=sms ? properties.getSms().getProvider() : properties.getEmail().getProvider();
            String reason="disabled".equals(provider) ? "CHANNEL_DISABLED" : null;
            if (reason==null && (sms ? blank(properties.getSms().getPersonalCostWarningTemplateCode()) || blank(properties.getSms().getSignName())
                    : blank(properties.getEmail().getAccountName()))) reason="TEMPLATE_MISSING";
            if (reason==null && blank(contact)) reason="CONTACT_MISSING";
            if (reason==null && !(sms ? contact.matches("1[3-9][0-9]{9}") : MessageRequestValidation.email(contact))) reason="CONTACT_INVALID";
            String masked=blank(contact) ? null : sms ? SensitiveUtil.maskPhone(contact) : SensitiveUtil.maskEmail(contact);
            return new ChannelReadiness(channel,reason==null,reason,masked);
        } catch (RuntimeException failure) { return new ChannelReadiness(channel,false,"STATE_UNAVAILABLE",null); }
    }
    private boolean blank(String value) { return value==null || value.isBlank(); }
}
