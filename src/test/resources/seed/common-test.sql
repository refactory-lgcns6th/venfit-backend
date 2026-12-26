-- 공동 시험 데이터: PR 1건(MAT-100110 2 EA)과 추천 업체 3곳. 값의 근거는 시험데이터/README.md
TRUNCATE venfit.conversation, venfit.purchase_request, venfit.eval_run, venfit.rfq, venfit.draft, venfit.mail_message, venfit.task_run,
    venfit.execution, venfit.tenant_code_map, venfit.raw_doc, venfit.work_record, venfit.app_config CASCADE;

-- 미러에는 개발 DB 시드가 있어 시험이 넣은 행만 지운다. 근거 번호가 다른 옛 시험 행도 업체·표현 번호로 찾는다.
DELETE FROM common_mirror.expression WHERE source_id = 900000001 OR term_id::text LIKE '20000000-0000-4000-8000-%';
DELETE FROM common_mirror.business_registration WHERE evidence_id = 900000001 OR vendor_id IN (1001, 1014, 1016);
DELETE FROM common_mirror.vendor WHERE evidence_id = 900000001 OR vendor_id IN (1001, 1014, 1016);
DELETE FROM common_mirror.evidence WHERE evidence_id = 900000001;
DELETE FROM common_mirror.source WHERE source_id = 900000001;

INSERT INTO common_mirror.source VALUES (900000001, '시험 출처');
INSERT INTO common_mirror.evidence (evidence_id, source_id, captured_at, locator) VALUES (900000001, 900000001, now(), 'test');
INSERT INTO common_mirror.vendor VALUES (1014, '유니진공', 900000001), (1001, '한결세라믹', 900000001), (1016, '진공그립텍', 900000001);
INSERT INTO common_mirror.business_registration VALUES ('0000001014', 1014, 900000001), ('0000001001', 1001, 900000001), ('0000001016', 1016, 900000001);

INSERT INTO venfit.conversation (conversation_id, tenant_id, emp_no, channel, status)
VALUES ('10000000-0000-4000-8000-0000000000f1', '00000000-0000-4000-8000-0000000000c1', 'M20101', 'REQUESTER', 'OPEN');
INSERT INTO venfit.purchase_request (purchase_request_id, tenant_id, conversation_id, requester_emp_no, buyer_emp_no, status, request_key, erp_pr_no, registered_at)
VALUES ('10000000-0000-4000-8000-000000000001', '00000000-0000-4000-8000-0000000000c1', '10000000-0000-4000-8000-0000000000f1',
        'M20101', 'P20101', 'REGISTERED', '10000000000040008000000000000001', '0010001046', now());
INSERT INTO venfit.purchase_request_line (purchase_request_line_id, tenant_id, purchase_request_id, line_no, raw_text, item_name, erp_item_code,
        specs, requested_qty, requested_uom, erp_qty, erp_uom, requested_delivery_date, line_status, erp_line_ref, recommended_at)
VALUES ('10000000-0000-4000-8000-000000000011', '00000000-0000-4000-8000-0000000000c1', '10000000-0000-4000-8000-000000000001', 1,
        '글라스 리프트 핀 2개', '글라스 리프트 핀', 'MAT-100110', '[{"name": "규격", "value": "알루미나 세라믹, φ6 x 120mm, CVD 서셉터용"}]',
        2, 'EA', 2, 'EA', '2027-01-20', 'REGISTERED', '00001', now());
INSERT INTO venfit.eval_run (eval_run_id, tenant_id, purchase_request_line_id, trigger, request_key, status, criteria, result, completed_at)
VALUES ('10000000-0000-4000-8000-000000000021', '00000000-0000-4000-8000-0000000000c1', '10000000-0000-4000-8000-000000000011',
        'PR_REGISTERED', 'seed', 'DONE', '{}', 'RECOMMENDED', now());
INSERT INTO venfit.eval_candidate (eval_candidate_id, tenant_id, eval_run_id, vendor_id, business_reg_no, is_existing_supplier, erp_vendor_code,
        erp_trading_status, spec_match, status, rank, shown_round)
SELECT ('10000000-0000-4000-8000-0000000000' || (30 + n))::uuid, '00000000-0000-4000-8000-0000000000c1', '10000000-0000-4000-8000-000000000021',
       vendor_id, reg_no, true, code, 'TRADABLE', 'VERIFIED', 'RECOMMENDABLE', n, 1
FROM (VALUES (1, 1014, '0000001014', 'V14'), (2, 1001, '0000001001', 'V01'), (3, 1016, '0000001016', 'V16')) v(n, vendor_id, reg_no, code);
INSERT INTO venfit.tenant_code_map (tenant_id, map_kind, source_key, source_text, vendor_id, status, confirmed_by, confirmed_at)
SELECT '00000000-0000-4000-8000-0000000000c1', 'ERP_VENDOR_CODE', code, name, vendor_id, 'CONFIRMED', 'seed', now()
FROM (VALUES ('V14', '유니진공', 1014), ('V01', '한결세라믹', 1001), ('V16', '진공그립텍', 1016)) v(code, name, vendor_id);
