package com.venfit.erp.port;

import com.venfit.erp.port.ErpModels.Inbox;
import com.venfit.erp.port.ErpModels.MailResult;
import com.venfit.erp.port.ErpModels.MailSend;

public interface MailConnector {

    String id();

    MailResult send(String token, String idempotencyKey, MailSend request);

    MailResult status(String token, String messageId);

    Inbox inbox(String token, String mailboxId, String since);

    byte[] raw(String token, String messageId);
}
