package com.venfit.backend.quote;

import com.venfit.backend.rfq.QuoteReplyClassified;
import com.venfit.backend.rfq.Replies;
import java.util.UUID;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** 회신(rfq)과 견적을 잇는다. 견적판은 분류와 같은 트랜잭션에서 만들어, 분류만 남고 견적이 빠지는 일이 없게 한다. */
@Component
class QuoteReplies implements MailTexts {

    private final Replies replies;
    private final Quotes quotes;

    QuoteReplies(Replies replies, Quotes quotes) {
        this.replies = replies;
        this.quotes = quotes;
    }

    @EventListener
    void open(QuoteReplyClassified reply) {
        quotes.open(reply.mailMessageId(), reply.hasBody());
    }

    @Override
    public String body(UUID mailMessageId) {
        return replies.bodyText(mailMessageId);
    }
}
