-- 임시: v5.6을 받기 전까지만 쓴다. API 명세서 v0.6과 개발 가이드라인(12/24)에는 있고 v5.5에는 없는 것.
SET LOCAL search_path = venfit;
ALTER TABLE rfq ALTER COLUMN reply_deadline DROP NOT NULL;
ALTER TABLE rfq_vendor ALTER COLUMN reply_deadline DROP NOT NULL;
ALTER TABLE rfq_vendor ADD COLUMN erp_rfq_no text;
ALTER TABLE handoff_receipt ADD COLUMN erp_revision int;
ALTER TABLE quote_comparison ADD COLUMN fallback_ack_by text, ADD COLUMN fallback_ack_at timestamptz;
CREATE TABLE mail_message_link (
    mail_message_link_id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id uuid NOT NULL,
    mail_message_id uuid NOT NULL REFERENCES mail_message,
    rfq_vendor_id uuid NOT NULL REFERENCES rfq_vendor,
    linked_by text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (mail_message_id, rfq_vendor_id)
);
