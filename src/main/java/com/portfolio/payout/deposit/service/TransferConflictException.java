package com.portfolio.payout.deposit.service;

/** 저장된 이체 식별자 또는 계좌별 원장 순번과 충돌했다. */
public final class TransferConflictException extends IllegalStateException {

    public enum Reason {
        DUPLICATE_UUID, DUPLICATE_ACCOUNT_SEQUENCE
    }

    private final Reason reason;

    /** 호출자가 원장 충돌 유형을 구분할 수 있도록 분류된 사유와 원인 예외를 보존한다. */
    TransferConflictException(Reason reason, Throwable cause) {
        super(switch (reason) {
            case DUPLICATE_UUID -> "이미 처리된 거래번호입니다.";
            case DUPLICATE_ACCOUNT_SEQUENCE -> "계좌별 원장 거래순번이 중복되었습니다.";
        }, cause);
        this.reason = reason;
    }

    /** UUID 중복과 계좌별 거래순번 중복을 구분하는 사유다. */
    public Reason getReason() {
        return reason;
    }
}
