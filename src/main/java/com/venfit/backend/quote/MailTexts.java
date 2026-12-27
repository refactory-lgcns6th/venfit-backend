package com.venfit.backend.quote;

import java.util.UUID;

/** 받은 메일의 본문. */
public interface MailTexts {

    String body(UUID mailMessageId);
}
