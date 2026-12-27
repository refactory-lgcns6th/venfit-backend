package com.venfit.sync;

/** 반영하면 안 되는 상태. 메시지는 task_run과 로그에 남으므로 주소와 키를 넣지 않는다. */
class SyncException extends RuntimeException {

    /** 문제가 생긴 쪽(U-100, U-101의 failedSide). */
    enum Side {
        CENTRAL,
        LOCAL
    }

    final Side side;

    SyncException(Side side, String message) {
        super(message);
        this.side = side;
    }

    static SyncException central(String message) {
        return new SyncException(Side.CENTRAL, message);
    }
}
