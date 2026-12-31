package com.venfit.backend.vendor;

/**
 * 수집 기록(eval_collect_item.subject_ref)에 적는 모델·사업장. 요청받은 값을 그대로 "모델|사업장"으로 적고, 없는 쪽은 비우며, 둘 다 없으면
 * null이다. T-10과 T-30이 함께 쓴다.
 */
record CollectScope(String productModelRef, String siteRef) {

    static CollectScope parse(String subjectRef) {
        if (subjectRef == null) {
            return new CollectScope(null, null);
        }
        String[] refs = subjectRef.split("\\|", -1);
        return new CollectScope(emptyToNull(refs[0]), emptyToNull(refs[1]));
    }

    String subjectRef() {
        return productModelRef == null && siteRef == null
                ? null
                : (productModelRef == null ? "" : productModelRef)
                        + "|"
                        + (siteRef == null ? "" : siteRef);
    }

    /**
     * 비교할 값으로 바꾸는 SQL. 공통 제품에 연결된 게시 품목은 그 제품으로 보고, 숫자 앞의 0은 없앤다. 둘 다 null일 수 있어 IS NOT DISTINCT
     * FROM으로 비교한다.
     */
    static String comparable(String subjectRef) {
        return """
        regexp_replace(COALESCE((SELECT 'product:' || product_id || substring(%1$s FROM '[|].*$') FROM common_mirror.listing_item
                  WHERE listing_item_id = substring(%1$s FROM '^listing_item:([0-9]+)[|]')::bigint), %1$s), '([:|])0+([0-9])', '\\1\\2', 'g')\
        """
                .formatted(subjectRef);
    }

    private static String emptyToNull(String ref) {
        return ref.isEmpty() ? null : ref;
    }
}
